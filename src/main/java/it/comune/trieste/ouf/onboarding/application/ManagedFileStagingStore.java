package it.comune.trieste.ouf.onboarding.application;

import java.io.IOException;
import java.io.InputStream;

public interface ManagedFileStagingStore {
  String put(InputStream content, long size, String mediaType) throws IOException;
  byte[] get(String ref);
  /** Whether the store itself says that the bytes are gone. A store that does not answer says nothing. */
  default boolean missing(String ref) { return false; }
  /** A fresh PUT has no registration. A journaled store fences late writers before deleting. */
  default void discard(String ref) { delete(ref); }
  /** Removes the bytes. Nothing changes when they are already gone. */
  void delete(String ref);
}
