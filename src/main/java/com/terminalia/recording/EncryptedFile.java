package com.terminalia.recording;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Files of chunks, each encrypted with AES-256-GCM. The file starts with a random salt, which its key is derived
 * from; a chunk's nonce is its number, so chunks can't be changed, reordered or left out unnoticed. A file that a
 * crash cut short is readable up to there.
 */
final class EncryptedFile {
  private static final int SALT_BYTES = 32;
  private static final int TAG_BYTES = 16;
  static final int MAX_CHUNK = 64 * 1024;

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

  static final class Writer implements AutoCloseable {
    private final OutputStream out;
    private final SecretKeySpec key;
    private long chunk;
    private long size;

    Writer(Path path, byte[] masterKey) throws IOException {
      Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      out = Files.newOutputStream(path, StandardOpenOption.WRITE);
      byte[] salt = new byte[SALT_BYTES];
      new SecureRandom().nextBytes(salt);
      key = fileKey(masterKey, salt);
      out.write(salt);
      size = SALT_BYTES;
    }

    void write(byte[] data) throws IOException {
      for (int from = 0; from < data.length; from += MAX_CHUNK) {
        byte[] plain = Arrays.copyOfRange(data, from, Math.min(data.length, from + MAX_CHUNK));
        byte[] encrypted;
        try {
          encrypted = cipher(Cipher.ENCRYPT_MODE, key, chunk++).doFinal(plain);
        } catch (GeneralSecurityException e) {
          throw new IOException(e);
        }
        out.write(ByteBuffer.allocate(4 + encrypted.length).putInt(encrypted.length).put(encrypted).array());
        size += 4 + encrypted.length;
      }
    }

    long size() {
      return size;
    }

    @Override
    public void close() throws IOException {
      out.close();
    }
  }

  static InputStream read(Path path, byte[] masterKey) throws IOException {
    DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)));
    try {
      byte[] salt = new byte[SALT_BYTES];
      in.readFully(salt);
      return new Reader(in, fileKey(masterKey, salt));
    } catch (IOException e) {
      in.close();
      throw e;
    }
  }

  private static final class Reader extends InputStream {
    private final DataInputStream in;
    private final SecretKeySpec key;
    private byte[] plain = new byte[0];
    private int position;
    private long chunk;

    Reader(DataInputStream in, SecretKeySpec key) {
      this.in = in;
      this.key = key;
    }

    private boolean fill() throws IOException {
      while (position == plain.length) {
        byte[] encrypted;
        try {
          int length = in.readInt();
          if (length < TAG_BYTES || length > MAX_CHUNK + TAG_BYTES) {
            throw new IOException("The recording is damaged");
          }
          encrypted = new byte[length];
          in.readFully(encrypted);
        } catch (EOFException e) {
          return false;
        }
        try {
          plain = cipher(Cipher.DECRYPT_MODE, key, chunk++).doFinal(encrypted);
        } catch (GeneralSecurityException e) {
          throw new IOException("The recording is damaged, or was encrypted with another key", e);
        }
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
