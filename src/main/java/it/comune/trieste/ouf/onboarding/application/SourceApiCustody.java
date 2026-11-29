package it.comune.trieste.ouf.onboarding.application;

import java.util.UUID;

/** The THS-only write boundary. The deposit exposes a read-only receipt by command. */
public interface SourceApiCustody {
  String store(String tenant, String slot, UUID command, byte[] secret);
  String readReceipt(String tenant, String slot, UUID command);
}
