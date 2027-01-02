package it.comune.trieste.ouf.onboarding.authorization;

import java.util.List;

/** Only returns verified, active people in the requested tenant. No token survives a call. */
interface MandateIam {
  record Person(String subject, String tenant, List<String> roles) {}
  record Authentication(Person person, String client, List<String> scopes, long expiresAtMs) {}

  Person current(String subject, String tenant, List<String> scopes);
  Authentication authenticate(String bearer);
}
