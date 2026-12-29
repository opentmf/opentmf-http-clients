package org.opentmf.client.starter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.opentmf.client.common.model.ClientProperties.Certificates;

/** When the first certificate of a client's configured store expires. */
final class CertificateExpiry {

  private CertificateExpiry() {
  }

  /**
   * The first expiry in the certificate chains of the store's private keys, or {@code null}
   * without a store or a certificate.
   */
  static @Nullable Instant ofKeyStore(Certificates.@Nullable KeyStore configured)
      throws GeneralSecurityException, IOException {
    if (configured == null) {
      return null;
    }
    var store = load(configured.getBase64Jks(), configured.getPassword());
    var certificates = new ArrayList<Certificate>();
    for (var alias : Collections.list(store.aliases())) {
      var chain = store.isKeyEntry(alias) ? store.getCertificateChain(alias) : null;
      if (chain != null) {
        certificates.addAll(List.of(chain));
      }
    }
    return first(certificates);
  }

  /**
   * The first expiry among the store's trusted certificates, or {@code null} without a store or a
   * certificate.
   */
  static @Nullable Instant ofTrustStore(Certificates.@Nullable TrustStore configured)
      throws GeneralSecurityException, IOException {
    if (configured == null) {
      return null;
    }
    var store = load(configured.getBase64Jks(), configured.getPassword());
    var certificates = new ArrayList<Certificate>();
    for (var alias : Collections.list(store.aliases())) {
      certificates.add(store.getCertificate(alias));
    }
    return first(certificates);
  }

  /** Reads the store as the client's own SSL set-up does. */
  private static KeyStore load(String base64, @Nullable String password)
      throws GeneralSecurityException, IOException {
    var store = KeyStore.getInstance(KeyStore.getDefaultType());
    store.load(new ByteArrayInputStream(Base64.getDecoder().decode(base64)),
        password == null ? null : password.toCharArray());
    return store;
  }

  private static @Nullable Instant first(List<Certificate> certificates) {
    return certificates.stream()
        .filter(X509Certificate.class::isInstance)
        .map(certificate -> ((X509Certificate) certificate).getNotAfter().toInstant())
        .min(Comparator.naturalOrder())
        .orElse(null);
  }
}
