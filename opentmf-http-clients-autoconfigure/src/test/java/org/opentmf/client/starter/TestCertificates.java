package org.opentmf.client.starter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.opentmf.client.common.model.ClientProperties;

/** Key and trust stores whose certificates expire after the lifetimes a test chooses. */
final class TestCertificates {

  static final String STORE_PASSWORD = "store-password";
  static final String KEY_PASSWORD = "key-password";
  static final String SUBJECT = "CN=meter-test-subject";
  static final String ALIAS = "meter-test-alias";

  private static final KeyPair KEYS = keys();

  private TestCertificates() {
  }

  /** A key store with one private key whose certificate chain has these lifetimes. */
  static ClientProperties.Certificates keyStore(Duration... chain) throws Exception {
    var store = emptyStore();
    var certificates = new Certificate[chain.length];
    for (int i = 0; i < chain.length; i++) {
      certificates[i] = certificate(chain[i]);
    }
    store.setKeyEntry(ALIAS, KEYS.getPrivate(), KEY_PASSWORD.toCharArray(), certificates);
    var keyStore = new ClientProperties.Certificates.KeyStore();
    keyStore.setBase64Jks(base64(store));
    keyStore.setPassword(STORE_PASSWORD);
    keyStore.setPkPassword(KEY_PASSWORD);
    var configured = new ClientProperties.Certificates();
    configured.setKeyStore(keyStore);
    return configured;
  }

  /** A trust store with one trusted certificate per lifetime. */
  static ClientProperties.Certificates.TrustStore trustStore(Duration... lifetimes)
      throws Exception {
    var store = emptyStore();
    for (int i = 0; i < lifetimes.length; i++) {
      store.setCertificateEntry(ALIAS + i, certificate(lifetimes[i]));
    }
    var trustStore = new ClientProperties.Certificates.TrustStore();
    trustStore.setBase64Jks(base64(store));
    trustStore.setPassword(STORE_PASSWORD);
    return trustStore;
  }

  private static KeyStore emptyStore() throws GeneralSecurityException, IOException {
    var store = KeyStore.getInstance("JKS");
    store.load(null, STORE_PASSWORD.toCharArray());
    return store;
  }

  private static String base64(KeyStore store) throws GeneralSecurityException, IOException {
    var out = new ByteArrayOutputStream();
    store.store(out, STORE_PASSWORD.toCharArray());
    return Base64.getEncoder().encodeToString(out.toByteArray());
  }

  private static X509Certificate certificate(Duration lifetime)
      throws GeneralSecurityException, OperatorCreationException {
    var name = new X500Name(SUBJECT);
    var now = Instant.now();
    var builder = new JcaX509v3CertificateBuilder(name, BigInteger.ONE,
        Date.from(now.minus(Duration.ofDays(400))), Date.from(now.plus(lifetime)), name,
        KEYS.getPublic());
    var signer = new JcaContentSignerBuilder("SHA256WithRSA").build(KEYS.getPrivate());
    return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
  }

  private static KeyPair keys() {
    try {
      var generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      return generator.generateKeyPair();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
