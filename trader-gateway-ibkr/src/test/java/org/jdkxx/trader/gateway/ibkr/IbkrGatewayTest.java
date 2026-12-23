package org.jdkxx.trader.gateway.ibkr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.ib.client.ContractDetails;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.jdkxx.trader.domain.Broker;
import org.jdkxx.trader.gateway.GatewayState;
import org.jdkxx.trader.gateway.RequestRejectedException;
import org.jdkxx.trader.gateway.support.ConnectionSupervisor;
import org.junit.jupiter.api.Test;

class IbkrGatewayTest {

  private static IbkrProperties props(
      boolean enabled, String host, Integer port, Integer clientId) {
    IbkrProperties d = IbkrProperties.disabled();
    return new IbkrProperties(
        enabled,
        true,
        host,
        port,
        clientId,
        null,
        "NASDAQ",
        d.connectTimeout(),
        d.requestTimeout(),
        d.heartbeatInterval(),
        d.heartbeatTimeout(),
        40,
        d.reconnect());
  }

  @Test
  void bothSendersShareOneWindow() {
    for (int configured : List.of(12, 40, 80)) {
      var shared = IbkrGateway.messageBudget(configured);
      int accepted = 0;
      for (int i = 0; i < 500; i++) if (shared.tryAcquire()) accepted++;
      assertThat(accepted).isEqualTo(Math.min(configured, 40));
    }
  }

  @Test
  void independentIdentityIsRequired() {
    var config = new IbkrGatewayConfiguration();
    var p = props(true, "h", 1, 12);
    for (String id : List.of("", "0", "-1", "12", "invalid"))
      assertThatThrownBy(() -> config.ibkrGateway(p, "DEV", id))
          .isInstanceOf(IllegalStateException.class);
    try (var g = config.ibkrGateway(p, "DEV", "13")) {
      assertThat(g.quoteLink().state()).isEqualTo("IDLE");
      assertThat(g.quoteLink().generation()).isZero();
    }
  }

  @Test
  void 未启用时状态为DISABLED且不校验连接参数() {
    IbkrGateway gateway = new IbkrGateway(IbkrProperties.disabled());

    assertThat(gateway.broker()).isEqualTo(Broker.IBKR);
    assertThat(gateway.enabled()).isFalse();
    assertThat(gateway.status().state()).isEqualTo(GatewayState.DISABLED);
    assertThat(gateway.status().healthy()).isTrue();
    assertThat(gateway.connect()).isCompleted();
    assertThat(gateway.accounts()).isCompletedExceptionally();
  }

  @Test
  void 启用但缺少host时拒绝构建() {
    assertThatThrownBy(() -> new IbkrGateway(props(true, "", 1, 1)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("trader.ibkr.host");
  }

  @Test
  void 启用且配置齐全时初始为DISCONNECTED且说明不含主机() {
    try (IbkrGateway gateway = new IbkrGateway(props(true, "h", 1, 12))) {
      assertThat(gateway.status().state()).isEqualTo(GatewayState.DISCONNECTED);
      assertThat(gateway.status().detail()).doesNotContain("h:");
      assertThat(gateway.status().facts()).containsEntry("accounts", "0");
    }
  }

  @Test
  void 未连接时账户查询异常完成_账户号为空直接拒绝() {
    IbkrGateway disabled = new IbkrGateway(IbkrProperties.disabled());
    assertThat(disabled.positions("ACCT-A")).isCompletedExceptionally();
    assertThat(disabled.accountSummary("ACCT-A")).isCompletedExceptionally();
    assertThatThrownBy(() -> disabled.positions(" ")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> disabled.accountSummary(null))
        .isInstanceOf(IllegalArgumentException.class);

    try (IbkrGateway gateway = new IbkrGateway(props(true, "h", 1, 12))) {
      assertThat(gateway.positions("ACCT-A"))
          .failsWithin(Duration.ofSeconds(1))
          .withThrowableOfType(java.util.concurrent.ExecutionException.class)
          .withCauseInstanceOf(org.jdkxx.trader.gateway.NotConnectedException.class);
      assertThat(gateway.accountSummary("ACCT-A"))
          .failsWithin(Duration.ofSeconds(1))
          .withThrowableOfType(java.util.concurrent.ExecutionException.class)
          .withCauseInstanceOf(org.jdkxx.trader.gateway.NotConnectedException.class);
    }
  }

  @Test
  void holdingYieldsToSelectionAndSharesPacingBackoff() {
    try (var connections = mockConstruction(IbkrConnection.class);
        var supervisors = mockConstruction(ConnectionSupervisor.class);
        var g = new IbkrGateway(props(true, "h", 1, 12))) {
      var c = connections.constructed().getFirst();
      when(supervisors.constructed().getFirst().isConnected()).thenReturn(true);
      when(c.isConnected()).thenReturn(true);
      var contract = new CompletableFuture<List<ContractDetails>>();
      when(c.contractDetails(any())).thenReturn(contract);
      when(c.historicalDailyBars(any(), any(), any(), any()))
          .thenReturn(
              CompletableFuture.failedFuture(
                  new RequestRejectedException(
                      Broker.IBKR, 162, "historical data pacing violation")));
      var date = LocalDate.of(2026, 12, 22);
      var job = g.splitAdjustedDailyBars(42, date, date);
      assertThat(g.tryHoldingBar(43, date)).isEmpty();
      contract.complete(List.of());
      assertThat(job).isCompletedExceptionally();
      assertThat(g.tryHoldingBar(43, date)).isEmpty();
      verify(c, never()).tryHoldingBar(any(), any(), any());
    }
  }
}
