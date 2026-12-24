package org.jdkxx.trader.gateway.ibkr;

import static org.assertj.core.api.Assertions.assertThat;

import com.ib.client.EClient;
import com.ib.client.EClientSocket;
import com.ib.client.EWrapper;
import com.ib.client.TickAttrib;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class TwsSdkTest {
  @Test
  void officialMacUnixDistribution() throws Exception {
    var source = EClient.class.getProtectionDomain().getCodeSource().getLocation();
    byte[] jar = Files.readAllBytes(Path.of(source.toURI()));
    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar));
    assertThat(sha).isEqualTo("60d2c96fc3adef5fe25fbfb55d9e599e185a5877394b610dcdc0eda89fb93283");
  }

  @Test
  void connectionAndQuoteApi() throws Exception {
    assertThat(EClient.class.getField("MAX_VERSION").getInt(null)).isEqualTo(226);
    EClientSocket.class.getMethod("eConnect", Socket.class, int.class);
    EWrapper.class.getMethod("tickPrice", int.class, int.class, double.class, TickAttrib.class);
    EWrapper.class.getMethod(
        "error", int.class, long.class, int.class, String.class, String.class);
  }
}
