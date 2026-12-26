package com.terminalia.recording;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;

/**
 * Files of chunks, each encrypted with AES-256-GCM. The file starts with a random salt, which its key is derived
 * from; a chunk's nonce is its number, so chunks can't be changed, reordered or left out unnoticed. A file that a
 * crash cut short is readable up to there.
 */
final class EncryptedFile {
  private static final int SALT_BYTES = 32;
  private static final int TAG_BYTES = 16;
  static final int MAX_CHUNK = 64 * 1024;
  static final long UNKNOWN_SIZE = -1;

  private EncryptedFile() {}

  static byte[] parseKey(String base64) {
    byte[] key = Base64.getDecoder().decode(base64.trim());
    if (key.length != 32) {
      throw new IllegalArgumentException("terminalia.recordings.key must be 32 bytes in Base64");
    }
    return key;
  }

  private static Cipher cipher(int mode, SecretKeySpec key, long chunk) throws IOException {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      byte[] nonce = ByteBuffer.allocate(12).putInt(0).putLong(chunk).array();
      cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
      return cipher;
    } catch (GeneralSecurityException e) {
      throw new IOException(e);
    }
  }

  private static SecretKeySpec fileKey(byte[] key, byte[] salt) throws IOException {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return new SecretKeySpec(mac.doFinal(salt), "AES");
    } catch (GeneralSecurityException e) {
      throw new IOException(e);
    }
  }

  /** The file's content is wrong, as opposed to the file not being accessible. */
  static final class DamagedException extends IOException {
    private static final long serialVersionUID = 1;

    /** Whether it may be only the key that's wrong: nothing could be decrypted with it. */
    final boolean maybeWrongKey;

    DamagedException(String message, boolean maybeWrongKey, @Nullable Throwable cause) {
      super(message, cause);
      this.maybeWrongKey = maybeWrongKey;
    }
  }

  static final class Writer implements RecordingFile {
    private final FileChannel out;
    private final SecretKeySpec key;
    private long chunk;
    private long size;

    /** Closes the file if this fails. A thread that writes must never be interrupted: that closes it as well. */
    Writer(FileChannel out, byte[] masterKey) throws IOException {
      this.out = out;
      byte[] salt = new byte[SALT_BYTES];
      new SecureRandom().nextBytes(salt);
      try {
        key = fileKey(masterKey, salt);
        write(ByteBuffer.wrap(salt));
      } catch (IOException e) {
        out.close();
        throw e;
      }
      size = SALT_BYTES;
    }

    private void write(ByteBuffer bytes) throws IOException {
      while (bytes.hasRemaining()) {
        out.write(bytes);
      }
    }

    @Override
    public void write(byte[] data) throws IOException {
      for (int from = 0; from < data.length; from += MAX_CHUNK) {
        byte[] plain = Arrays.copyOfRange(data, from, Math.min(data.length, from + MAX_CHUNK));
        byte[] encrypted;
        try {
          encrypted = cipher(Cipher.ENCRYPT_MODE, key, chunk++).doFinal(plain);
        } catch (GeneralSecurityException e) {
          throw new IOException(e);
        }
        write(ByteBuffer.allocate(4 + encrypted.length).putInt(encrypted.length).put(encrypted).flip());
        size += 4 + encrypted.length;
      }
    }

    @Override
    public void sync() throws IOException {
      out.force(true);
    }

    @Override
    public long size() {
      return size;
    }

    @Override
    public void close() throws IOException {
      out.close();
    }
  }

  /**
   * Reads the first {@code size} bytes of the file, or all of it if that's {@link #UNKNOWN_SIZE}. With a size, it's an
   * error if the file has been cut short; what follows them is ignored.
   */
  static Reader read(Path path, byte[] masterKey, long size) throws IOException {
    DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)));
    try {
      byte[] salt = new byte[SALT_BYTES];
      in.readFully(salt);
      return new Reader(in, fileKey(masterKey, salt), size);
    } catch (EOFException e) {
      in.close();
      throw new DamagedException("The recording has been cut short", false, e);
    } catch (IOException e) {
      in.close();
      throw e;
    }
  }

  static final class Reader extends InputStream {
    private final DataInputStream in;
    private final SecretKeySpec key;
    private final long size;
    private byte[] plain = new byte[0];
    private int position;
    private long chunk;
    private long consumed = SALT_BYTES;

    private Reader(DataInputStream in, SecretKeySpec key, long size) {
      this.in = in;
      this.key = key;
      this.size = size;
    }

    /** How much of the file the chunks so far take up. */
    long consumed() {
      return consumed;
    }

    /** The next chunk's content, or null at the end. */
    byte @Nullable [] next() throws IOException {
      if (size != UNKNOWN_SIZE && consumed >= size) {
        return null;
      }
      byte[] encrypted;
      try {
        int length = in.readInt();
        if (length < TAG_BYTES || length > MAX_CHUNK + TAG_BYTES) {
          throw new DamagedException("The recording is damaged", false, null);
        }
        encrypted = new byte[length];
        in.readFully(encrypted);
      } catch (EOFException e) {
        if (size == UNKNOWN_SIZE) {
          return null;
        }
        throw new DamagedException("The recording has been cut short", false, e);
      }
      try {
        byte[] content = cipher(Cipher.DECRYPT_MODE, key, chunk).doFinal(encrypted);
        chunk++;
        consumed += 4 + encrypted.length;
        return content;
      } catch (GeneralSecurityException e) {
        throw new DamagedException("The recording is damaged, or was encrypted with another key", chunk == 0, e);
      }
    }

    private boolean fill() throws IOException {
      while (position == plain.length) {
        byte[] content = next();
        if (content == null) {
          return false;
        }
        plain = content;
        position = 0;
      }
      return true;
    }

    @Override
    public int read() throws IOException {
      return fill() ? plain[position++] & 0xff : -1;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
      if (length == 0) {
        return 0;
      }
      if (!fill()) {
        return -1;
      }
      int count = Math.min(length, plain.length - position);
      System.arraycopy(plain, position, target, offset, count);
      position += count;
      return count;
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }
}
