package org.shp.clinical.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * The vault refuses to start without its keys unless the dev or test profile is active, and
 * supports multi-version encryption and hash key rotation.
 */
class NationalIdVaultTest {
  private static final String KEY = keyBytes(32, (byte) 0);
  private static final String KEY_V1 = keyBytes(32, (byte) 1);
  private static final String KEY_V2 = keyBytes(32, (byte) 2);
  private static final String KEY_V3 = keyBytes(32, (byte) 3);
  private static final String SHORT_KEY = keyBytes(16, (byte) 4);

  private static String keyBytes(int length, byte fill) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, fill);
    return Base64.getEncoder().encodeToString(bytes);
  }

  private static MockEnvironment env(String... profiles) {
    MockEnvironment env = new MockEnvironment();
    env.setActiveProfiles(profiles);
    return env;
  }

  @Test
  void missingKeysFailTheStartupInAProductionLikeProfile() {
    assertThatThrownBy(() -> new NationalIdVault("", "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("SHP_CLINICAL_NATIONAL_ID_ENC_KEY");
    assertThatThrownBy(() -> new NationalIdVault("", "", env()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new NationalIdVault(KEY, " ", env("uat")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("SHP_CLINICAL_NATIONAL_ID_HASH_KEY");
  }

  @Test
  void devAndTestProfilesFallBackToARandomKey() {
    for (String profile : new String[] {"dev", "test"}) {
      NationalIdVault vault = new NationalIdVault("", "", env(profile));
      assertThat(vault.decrypt(vault.encrypt("012345678901"))).isEqualTo("012345678901");
    }
  }

  @Test
  void configuredKeysAreUsedInAnyProfile() {
    NationalIdVault vault = new NationalIdVault(KEY, KEY, env("prod"));
    assertThat(vault.decrypt(vault.encrypt("012345678901"))).isEqualTo("012345678901");
    assertThat(vault.hash("012345678901")).isEqualTo(vault.hash("012345678901"));
  }

  /** AC-ID.1: the stored value really is AES-256-GCM (checked with plain JCE, not the vault). */
  @Test
  void theStoredValueIsAes256GcmAndATamperedTagIsRefused() throws Exception {
    NationalIdVault vault = new NationalIdVault(KEY_V1, KEY_V1, env("prod"));
    byte[] stored = Base64.getDecoder().decode(vault.encrypt("012345678901"));
    byte[] key = Base64.getDecoder().decode(KEY_V1);
    assertThat(key).hasSize(32);
    // 12-byte IV, 12 bytes of ciphertext, 16-byte tag.
    assertThat(stored).hasSize(12 + 12 + 16);

    assertThat(new String(gcmOpen(key, stored), StandardCharsets.UTF_8)).isEqualTo("012345678901");

    byte[] tampered = stored.clone();
    tampered[tampered.length - 1] ^= 1;
    assertThatThrownBy(() -> gcmOpen(key, tampered)).isInstanceOf(AEADBadTagException.class);
    assertThatThrownBy(() -> vault.decrypt(Base64.getEncoder().encodeToString(tampered)))
        .isInstanceOf(IllegalStateException.class);

    assertThatThrownBy(() -> new NationalIdVault(SHORT_KEY, KEY_V1, env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("enc-key must be 32 bytes");
  }

  private static byte[] gcmOpen(byte[] key, byte[] stored) throws GeneralSecurityException {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(
        Cipher.DECRYPT_MODE,
        new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(128, stored, 0, 12));
    return cipher.doFinal(stored, 12, stored.length - 12);
  }

  @Test
  void keyVersionDefaultsToV1AndSupportsCustomVersion() {
    NationalIdVault defaultVault = new NationalIdVault(KEY_V1, KEY_V1, env("prod"));
    assertThat(defaultVault.keyVersion()).isEqualTo("v1");

    NationalIdVault customVault = new NationalIdVault(KEY_V2, KEY_V2, "v2", "", "", env("prod"));
    assertThat(customVault.keyVersion()).isEqualTo("v2");

    assertThatThrownBy(() -> new NationalIdVault(KEY_V1, KEY_V1, " ", "", "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("key-version");
  }

  @Test
  void decryptSupportsPreviousKeyVersionAfterRotation() {
    NationalIdVault v1Vault = new NationalIdVault(KEY_V1, KEY_V1, "v1", "", "", env("prod"));
    String v1Ciphertext = v1Vault.encrypt("012345678901");

    NationalIdVault rotatedVault =
        new NationalIdVault(KEY_V2, KEY_V2, "v2", "v1=" + KEY_V1, "", env("prod"));
    String v2Ciphertext = rotatedVault.encrypt("098765432109");

    assertThat(rotatedVault.decrypt(v1Ciphertext, "v1")).isEqualTo("012345678901");
    assertThat(rotatedVault.decrypt(v2Ciphertext, "v2")).isEqualTo("098765432109");
    assertThat(rotatedVault.decrypt(v2Ciphertext)).isEqualTo("098765432109");
  }

  @Test
  void nullKeyVersionFallsBackToV1WhenPresentElseActiveKey() {
    NationalIdVault v1Vault = new NationalIdVault(KEY_V1, KEY_V1, "v1", "", "", env("prod"));
    String v1Ciphertext = v1Vault.encrypt("012345678901");

    NationalIdVault rotatedWithV1 =
        new NationalIdVault(KEY_V2, KEY_V2, "v2", "v1=" + KEY_V1, "", env("prod"));
    assertThat(rotatedWithV1.decrypt(v1Ciphertext, null)).isEqualTo("012345678901");

    NationalIdVault v2Only = new NationalIdVault(KEY_V2, KEY_V2, "v2", "", "", env("prod"));
    String v2Ciphertext = v2Only.encrypt("098765432109");
    assertThat(v2Only.decrypt(v2Ciphertext, null)).isEqualTo("098765432109");
  }

  @Test
  void unknownKeyVersionThrowsIllegalStateException() {
    NationalIdVault vault = new NationalIdVault(KEY_V2, KEY_V2, "v2", "", "", env("prod"));
    String ciphertext = vault.encrypt("012345678901");

    assertThatThrownBy(() -> vault.decrypt(ciphertext, "v99"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("v99");
  }

  @Test
  void hashesReturnsActiveHmacFirstFollowedByDistinctPreviousKeyHmacs() {
    NationalIdVault v0Vault = new NationalIdVault(KEY_V3, KEY_V3, "v0", "", "", env("prod"));
    NationalIdVault v1Vault = new NationalIdVault(KEY_V1, KEY_V1, "v1", "", "", env("prod"));
    NationalIdVault v2Vault =
        new NationalIdVault(
            KEY_V2, KEY_V2, "v2", "", "v1=" + KEY_V1 + ",v0=" + KEY_V3, env("prod"));

    assertThat(v1Vault.hashes("012345678901")).containsExactly(v1Vault.hash("012345678901"));
    assertThat(v2Vault.hashes("012345678901"))
        .containsExactly(
            v2Vault.hash("012345678901"),
            v1Vault.hash("012345678901"),
            v0Vault.hash("012345678901"));

    NationalIdVault overlappingMaterial =
        new NationalIdVault(
            KEY_V2, KEY_V2, "v2", "", "v1=" + KEY_V2 + ",v0=" + KEY_V1, env("prod"));
    assertThat(overlappingMaterial.hashes("012345678901"))
        .containsExactly(v2Vault.hash("012345678901"), v1Vault.hash("012345678901"));
  }

  @Test
  void invalidPreviousKeysFailStartup() {
    // Malformed entries
    assertThatThrownBy(() -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "v1", "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("version=base64");
    assertThatThrownBy(
            () -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "=" + KEY_V1, "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("version=base64");
    assertThatThrownBy(() -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "v1=", "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("version=base64");
    assertThatThrownBy(
            () -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "v1=" + KEY_V1 + ",", "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("version=base64");
    assertThatThrownBy(
            () -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "v1=not!base64", "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("invalid base64");

    // Wrong key length
    assertThatThrownBy(
            () -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "v1=" + SHORT_KEY, "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("32 bytes");
    assertThatThrownBy(
            () -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "", "v1=" + SHORT_KEY, env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("32 bytes");

    // Duplicate version
    assertThatThrownBy(() ->
            new NationalIdVault(
                KEY_V2, KEY_V2, "v2", "v1=" + KEY_V1 + ",v1=" + KEY_V3, "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("duplicate key version");

    // Collides with active key version
    assertThatThrownBy(
            () -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "v2=" + KEY_V1, "", env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("active key-version");
    assertThatThrownBy(
            () -> new NationalIdVault(KEY_V2, KEY_V2, "v2", "", "v2=" + KEY_V1, env("prod")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("active key-version");
  }
}
