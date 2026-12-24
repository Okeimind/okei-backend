package io.github.okeimind.api.ratelimit;

import io.github.okeimind.api.internal.ratelimit.BucketAdmission;
import java.util.Objects;

/**
 * Teto de linhas novas de uma classe por endereço, um para o IPv4 e outro para o IPv6. As redes de
 * 64 bits de um bloco de IPv6 são muitas, e quem as percorre esgota só o teto do IPv6: o endereço
 * IPv4 novo continua a ter o seu balde.
 */
record AddressAdmission(BucketAdmission ipv4, BucketAdmission ipv6) {

  /** Sem teto. */
  static final AddressAdmission ANY =
      new AddressAdmission(BucketAdmission.ANY, BucketAdmission.ANY);

  AddressAdmission {
    Objects.requireNonNull(ipv4, "ipv4");
    Objects.requireNonNull(ipv6, "ipv6");
  }

  /** O teto da família do endereço. */
  BucketAdmission of(ClientAddress address) {
    return address.isIpv4() ? ipv4 : ipv6;
  }
}
