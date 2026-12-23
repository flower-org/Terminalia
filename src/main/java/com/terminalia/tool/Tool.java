package com.terminalia.tool;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** A program users may be allowed to run. */
public record Tool(
    String id,
    String name,
    @Nullable String description,
    Backend backend,
    /* For SSH: host or host:port */
    @Nullable String host,
    /* The local account, or for SSH the remote one */
    String runAs,
    /* An absolute path. For PODMAN it may be absent: the image's entrypoint */
    @Nullable String executable,
    List<String> args,
    /* Environment variables; like args, their values may have secrets in them */
    Map<String, String> env,
    /* For PODMAN */
    @Nullable Container container,
    List<Param> params,
    Recording recording) {

  public enum Backend { LOCAL, SSH, PODMAN }

  public enum Recording {
    OFF,
    /** The tool goes on if recording fails. */
    BEST_EFFORT,
    /** The tool is terminated if recording fails. */
    REQUIRED
  }

  public enum Type { STRING, INTEGER, BOOLEAN, ENUM }

  public record Container(
      String image, String network, List<Mount> mounts, @Nullable String memory, @Nullable Integer pids, boolean writable) {}

  public record Mount(String source, String target, boolean writable) {}

  public record Param(
      String name,
      @Nullable String label,
      @Nullable String description,
      Type type,
      boolean required,
      boolean sensitive,
      /* The value's text, whatever the type */
      @Nullable String defaultValue,
      @Nullable Long min,
      @Nullable Long max,
      @Nullable Integer maxLength,
      @Nullable String pattern,
      List<String> values,
      boolean allowLeadingDash) {}

  /** The definition with its version: stored beside it, as it isn't part of what's compared to find changes. */
  public record Versioned(Tool tool, long version) {}
}
