package org.shp.clinical.infra;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * The citizen identity number (CCCD) at rest (01 §4.1; 03 §2.2): AES-256-GCM ciphertext ({@code
 * search.nationalIdEnc}), HMAC-SHA-256 for uniqueness ({@code search.nationalIdHash}) and the last
 * four digits for display. The clear number is never stored, logged or put in an event.
 *
 * <p>Keys: {@code shp.clinical.national-id.enc-key} and {@code hash-key} (base64, 32 bytes each;
 * environment {@code SHP_CLINICAL_NATIONAL_ID_ENC_KEY} / {@code SHP_CLINICAL_NATIONAL_ID_HASH_KEY},
 * provisioned from OCI Vault via External Secrets Operator per ADR-0025). Key rotation uses {@code
 * shp.clinical.national-id.key-version} ({@code SHP_CLINICAL_NATIONAL_ID_KEY_VERSION}, default
 * {@code v1}) together with {@code previous-enc-keys} and {@code previous-hash-keys}
 * (comma-separated {@code version=base64}, 32 bytes each). Outside the {@code dev} and {@code test}
 * Spring profiles a missing active key fails the startup, because a random key would make every
 * stored number unreadable after a restart or on another replica. In those two profiles a random
 * per-process key is generated with a warning.
 */
@Component
public class NationalIdVault {
  private static final Logger LOG = LoggerFactory.getLogger(NationalIdVault.class);
  static final int KEY_BYTES = 32;
  static final String DEFAULT_KEY_VERSION = "v1";
  private static final Pattern KEY_VERSION_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,32}$");
  private static final int IV_BYTES = 12;
  private static final int TAG_BITS = 128;

  private final String keyVersion;
  private final SecretKeySpec encKey;
  private final SecretKeySpec hashKey;
  private final Map<String, SecretKeySpec> encKeys;
  private final List<SecretKeySpec> previousHashKeys;
  private final SecureRandom random = new SecureRandom();

  public NationalIdVault(String encKey, String hashKey, Environment env) {
    this(encKey, hashKey, DEFAULT_KEY_VERSION, "", "", env);
  }

  @Autowired
  public NationalIdVault(
      @Value("${shp.clinical.national-id.enc-key:}") String encKey,
      @Value("${shp.clinical.national-id.hash-key:}") String hashKey,
      @Value("${shp.clinical.national-id.key-version:v1}") String keyVersion,
      @Value("${shp.clinical.national-id.previous-enc-keys:}") String previousEncKeys,
      @Value("${shp.clinical.national-id.previous-hash-keys:}") String previousHashKeys,
      Environment env) {
    if (keyVersion == null || keyVersion.isBlank()) {
      throw new IllegalStateException(
          "shp.clinical.national-id.key-version must not be blank"
              + " (SHP_CLINICAL_NATIONAL_ID_KEY_VERSION)");
    }
    if (!KEY_VERSION_PATTERN.matcher(keyVersion).matches()) {
      throw new IllegalStateException(
          "shp.clinical.national-id.key-version has invalid national ID key version format");
    }
    this.keyVersion = keyVersion;
    boolean randomAllowed = env.acceptsProfiles(Profiles.of("dev", "test"));
    this.encKey = new SecretKeySpec(key(encKey, "enc-key", randomAllowed), "AES");
    this.hashKey = new SecretKeySpec(key(hashKey, "hash-key", randomAllowed), "HmacSHA256");

    Map<String, SecretKeySpec> encRing = new LinkedHashMap<>();
    encRing.put(this.keyVersion, this.encKey);
    encRing.putAll(parsePreviousKeys(previousEncKeys, "previous-enc-keys", "AES", this.keyVersion));
    this.encKeys = Collections.unmodifiableMap(encRing);

    Map<String, SecretKeySpec> prevHashRing =
        parsePreviousKeys(previousHashKeys, "previous-hash-keys", "HmacSHA256", this.keyVersion);
    this.previousHashKeys = List.copyOf(prevHashRing.values());
  }

  private byte[] key(String configured, String name, boolean randomAllowed) {
    if (configured == null || configured.isBlank()) {
      if (!randomAllowed) {
        throw new IllegalStateException(
            "shp.clinical.national-id."
                + name
                + " is not set (SHP_CLINICAL_NATIONAL_ID_"
                + name.replace('-', '_').toUpperCase(Locale.ROOT)
                + "): it is required outside the dev and test profiles");
      }
      LOG.warn(
          "shp.clinical.national-id.{} is not set: using a random per-process key; stored national"
              + " ID numbers cannot be read after a restart",
          name);
      byte[] k = new byte[KEY_BYTES];
      random.nextBytes(k);
      return k;
    }
    byte[] k;
    try {
      k = Base64.getDecoder().decode(configured.strip());
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException(
          "shp.clinical.national-id." + name + " must be valid base64", e);
    }
    if (k.length != KEY_BYTES) {
      throw new IllegalStateException("shp.clinical.national-id." + name + " must be 32 bytes");
    }
    return k;
  }

  private static Map<String, SecretKeySpec> parsePreviousKeys(
      String configured, String name, String algorithm, String activeKeyVersion) {
    if (configured == null || configured.isBlank()) {
      return Map.of();
    }
    Map<String, SecretKeySpec> parsed = new LinkedHashMap<>();
    String[] entries = configured.split(",", -1);
    for (int idx = 0; idx < entries.length; idx++) {
      String entry = entries[idx].strip();
      int eq = entry.indexOf('=');
      if (eq <= 0 || eq == entry.length() - 1) {
        throw new IllegalStateException(
            "shp.clinical.national-id."
                + name
                + " entry at index "
                + idx
                + " must be formatted as version=base64");
      }
      String version = entry.substring(0, eq);
      String encoded = entry.substring(eq + 1).strip();
      if (version.isEmpty() || encoded.isEmpty()) {
        throw new IllegalStateException(
            "shp.clinical.national-id."
                + name
                + " entry at index "
                + idx
                + " must be formatted as version=base64");
      }
      if (!KEY_VERSION_PATTERN.matcher(version).matches()) {
        throw new IllegalStateException(
            "shp.clinical.national-id."
                + name
                + " entry at index "
                + idx
                + " has invalid national ID key version format");
      }
      if (version.equals(activeKeyVersion)) {
        throw new IllegalStateException(
            "shp.clinical.national-id."
                + name
                + " entry at index "
                + idx
                + " must not collide with active key-version");
      }
      if (parsed.containsKey(version)) {
        throw new IllegalStateException(
            "shp.clinical.national-id."
                + name
                + " entry at index "
                + idx
                + " contains duplicate key version");
      }
      byte[] rawKey;
      try {
        rawKey = Base64.getDecoder().decode(encoded);
      } catch (IllegalArgumentException e) {
        throw new IllegalStateException(
            "shp.clinical.national-id." + name + " entry at index " + idx + " has invalid base64");
      }
      if (rawKey.length != KEY_BYTES) {
        throw new IllegalStateException(
            "shp.clinical.national-id." + name + " entry at index " + idx + " must be 32 bytes");
      }
      parsed.put(version, new SecretKeySpec(rawKey, algorithm));
    }
    return parsed;
  }

  /** Active key version used for new encryptions and primary hashes. */
  public String keyVersion() {
    return keyVersion;
  }

  /** base64(iv || ciphertext+tag). */
  public String encrypt(String number) {
    try {
      byte[] iv = new byte[IV_BYTES];
      random.nextBytes(iv);
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.ENCRYPT_MODE, encKey, new GCMParameterSpec(TAG_BITS, iv));
      byte[] ct = c.doFinal(number.getBytes(StandardCharsets.UTF_8));
      return Base64.getEncoder()
          .encodeToString(ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("national ID encryption failed", e);
    }
  }

  public String decrypt(String stored) {
    return decrypt(stored, keyVersion);
  }

  public String decrypt(String stored, String keyVersion) {
    SecretKeySpec key;
    if (keyVersion == null) {
      key = encKeys.getOrDefault(DEFAULT_KEY_VERSION, encKey);
    } else {
      key = encKeys.get(keyVersion);
      if (key == null) {
        throw new IllegalStateException("unknown national ID key version: " + keyVersion);
      }
    }
    try {
      byte[] all = Base64.getDecoder().decode(stored);
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, all, 0, IV_BYTES));
      return new String(c.doFinal(all, IV_BYTES, all.length - IV_BYTES), StandardCharsets.UTF_8);
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      throw new IllegalStateException("national ID decryption failed", e);
    }
  }

  /** Keyed hash, so equal numbers can be found without storing them (hex). */
  public String hash(String number) {
    return hmac(number, hashKey);
  }

  /**
   * Keyed hashes for lookup across key rotations: active HMAC first, followed by distinct HMACs
   * computed with all configured previous hash keys.
   */
  public List<String> hashes(String number) {
    if (previousHashKeys.isEmpty()) {
      return List.of(hmac(number, hashKey));
    }
    Set<String> result = new LinkedHashSet<>();
    result.add(hmac(number, hashKey));
    for (SecretKeySpec prev : previousHashKeys) {
      result.add(hmac(number, prev));
    }
    return List.copyOf(result);
  }

  private String hmac(String number, SecretKeySpec key) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(key);
      return HexFormat.of().formatHex(mac.doFinal(number.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("national ID hashing failed", e);
    }
  }

  /** {@code ********1234}: what every response shows. */
  public static String mask(String last4) {
    return "********" + last4;
  }
}
