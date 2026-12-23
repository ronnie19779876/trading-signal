package org.jdkxx.trader.gateway.ibkr;

import com.ib.client.Contract;
import java.util.Set;

interface HoldingQuoteBook {
  void ensure(String key, Contract src);

  void retain(Set<String> keys);

  int size();

  void clear(boolean cancel);
}
