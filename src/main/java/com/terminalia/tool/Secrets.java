package com.terminalia.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Passwords and tokens that tools need and their users must not see: one file each, named by the secret, in a
 * directory only the gateway can read. Tools refer to them as {@code {secret:name}}; they're never in the database.
 */
public final class Secrets {
  static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
  /** Shorter ones would turn up in ordinary output, and masking them there would tell what they are. */
  static final int MIN_LENGTH = 8;

  private final @Nullable Path directory;

  public Secrets(@Nullable Path directory) {
    this.directory = directory;
  }

  /** Read on every use, so a changed secret applies to the next launch. */
  public String get(String name) throws IOException {
    if (directory == null || !NAME.matcher(name).matches()) {
      throw new IOException("No secret " + name + ": terminalia.secrets.directory isn't set");
    }
    String value = Files.readString(directory.resolve(name)).strip();
    if (value.length() < MIN_LENGTH || value.chars().anyMatch(Character::isISOControl)) {
      throw new IOException("Secret " + name + " must be one line of at least " + MIN_LENGTH + " characters");
    }
    return value;
  }
}
