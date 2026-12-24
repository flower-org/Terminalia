package com.terminalia.tool;

import java.util.ArrayList;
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
      boolean allowLeadingDash) {

    /** What would show a sensitive value to users, or leave it unmasked. Empty for one that isn't sensitive. */
    List<String> sensitiveProblems() {
      List<String> problems = new ArrayList<>();
      if (sensitive) {
        // Defaults and lists of values are sent to the browser, for the form
        if (type != Type.STRING || !values.isEmpty()) {
          problems.add("only a string can be sensitive");
        }
        if (defaultValue != null) {
          problems.add("a sensitive parameter can't have a default; use {secret:name} in args or env");
        }
        if (maxLength != null && maxLength < Masker.MIN_LENGTH) {
          problems.add(
              "a sensitive value needs at least " + Masker.MIN_LENGTH + " characters, so maxLength can't be less");
        }
      }
      return problems;
    }
  }

  /** The definition with its version: stored beside it, as it isn't part of what's compared to find changes. */
  public record Versioned(Tool tool, long version) {}
}
