package com.terminalia.tool;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonValue;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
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
    List<Arg> args,
    /* Environment variables; like args, their values may have secrets in them */
    Map<String, String> env,
    /* For PODMAN */
    @Nullable Container container,
    List<Param> params,
    Recording recording,
    /* Whether users see the command: its fixed arguments in the form, and a preview */
    boolean showCommand,
    /* Whether only a role that names the tool can allow it, not one that allows its zone or system */
    boolean explicitLaunch) {

  /** Always so for Podman. */
  public boolean needsExplicitLaunch() {
    return explicitLaunch || backend == Backend.PODMAN;
  }

  public enum Backend { LOCAL, SSH, PODMAN }

  public enum Recording {
    OFF,
    /** The tool goes on if recording fails. */
    BEST_EFFORT,
    /** The tool is terminated if recording fails. */
    REQUIRED
  }

  public enum Type { STRING, INTEGER, NUMBER, BOOLEAN, ENUM }

  public record Container(
      String image, String network, List<Mount> mounts, @Nullable String memory, @Nullable Integer pids, boolean writable) {}

  public record Mount(String source, String target, boolean writable) {}

  /**
   * One entry of the command line, which becomes no argument, one or two. If its parameter is left out, so is all of it.
   *
   * @param text the text with its placeholders, or the name of the option or flag. Null for PARAM
   * @param param null for TEXT
   * @param hidden never shown to users, even if the command is
   */
  public record Arg(Kind kind, @Nullable String text, @Nullable String param, boolean hidden) {
    public enum Kind {
      /** Always there. {@code {parameter}} and {@code {secret:name}} are replaced in it. */
      TEXT,
      /** The parameter's value. */
      PARAM,
      /** The option's name, and the parameter's value as an argument of its own. */
      OPTION,
      /** {@code name=value} in one argument. */
      JOINED,
      /** The name, if the parameter is true. */
      FLAG
    }

    public static Arg text(String text) {
      return new Arg(Kind.TEXT, text, null, false);
    }

    /** How it's stored: plain text as a string, as before there were other kinds. */
    @JsonValue
    Object stored() {
      if (kind == Kind.TEXT && !hidden && text != null) {
        return text;
      }
      Map<String, Object> stored = new LinkedHashMap<>();
      stored.put("kind", kind.name());
      stored.put("text", text);
      stored.put("param", param);
      stored.put("hidden", hidden);
      return stored;
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static Arg read(Object stored) {
      if (stored instanceof Map<?, ?> fields) {
        return new Arg(
            Kind.valueOf(String.valueOf(fields.get("kind"))),
            (String) fields.get("text"),
            (String) fields.get("param"),
            Boolean.TRUE.equals(fields.get("hidden")));
      }
      return text(String.valueOf(stored));
    }
  }

  /** Stored with what {@link #isNumeric} says, which isn't read back: it follows from the type. */
  @JsonIgnoreProperties(value = "numeric", allowGetters = true)
  public record Param(
      String name,
      @Nullable String label,
      @Nullable String description,
      Type type,
      boolean required,
      boolean sensitive,
      /* The value's text, whatever the type */
      @Nullable String defaultValue,
      /* For numbers, as decimal() returns them */
      @Nullable BigDecimal min,
      @Nullable BigDecimal max,
      @Nullable Integer maxLength,
      @Nullable String pattern,
      List<String> values,
      boolean allowLeadingDash,
      /* Whether the user can leave it out, with everything that belongs to it on the command line */
      boolean optional,
      /* For an optional one: whether it's left out unless the user includes it */
      boolean startsOmitted,
      /* Offered in the form for a string or number. Other values are just as good */
      List<String> suggestions,
      /*
       * Only in a variant: what it narrows the parameter to, as a role's limit did before variants. The parameter keeps
       * its type and its own checks, and can't be left out; its default counts only if the limit allows it
       */
      @Nullable Limit limit) {

    public Param {
      // Tools stored by earlier versions have none
      suggestions = Objects.requireNonNullElse(suggestions, List.of());
    }

    /** One that a variant doesn't narrow. */
    public Param(
        String name, @Nullable String label, @Nullable String description, Type type, boolean required,
        boolean sensitive, @Nullable String defaultValue, @Nullable BigDecimal min, @Nullable BigDecimal max,
        @Nullable Integer maxLength, @Nullable String pattern, List<String> values, boolean allowLeadingDash,
        boolean optional, boolean startsOmitted, List<String> suggestions) {
      this(
          name, label, description, type, required, sensitive, defaultValue, min, max, maxLength, pattern, values,
          allowLeadingDash, optional, startsOmitted, suggestions, null);
    }

    /** The same, narrowed to {@code limit}, or not at all if it's null. */
    public Param limited(@Nullable Limit limit) {
      return new Param(
          name, label, description, type, required, sensitive, defaultValue, min, max, maxLength, pattern, values,
          allowLeadingDash, optional, startsOmitted, suggestions, limit);
    }

    public boolean isNumeric() {
      return type == Type.INTEGER || type == Type.NUMBER;
    }

    /** What would show a sensitive value to users, or leave it unmasked. Empty for one that isn't sensitive. */
    List<String> sensitiveProblems() {
      List<String> problems = new ArrayList<>();
      if (sensitive) {
        // Defaults and lists of values are sent to the browser, for the form
        if (type != Type.STRING || !values.isEmpty()) {
          problems.add("only a string can be sensitive");
        }
        if (!suggestions.isEmpty()) {
          problems.add("a sensitive parameter can't have suggestions, as users would see them");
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

  /** Not {@code secret:name}, or anything else that has a meaning of its own in arguments. */
  static final Pattern PARAM_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");

  /**
   * Whether a number is exact everywhere: browsers keep 15 digits. Others are refused rather than rounded, as a rounded
   * one might be on the other side of a limit. This also keeps 1e999999999 from being written in full.
   */
  static boolean isSupported(BigDecimal number) {
    BigDecimal shortest = number.stripTrailingZeros();
    return shortest.precision() <= 15 && Math.abs((long) shortest.scale()) <= 30;
  }

  /** The same number always looks the same: without an exponent, or zeros at its end. Only for supported ones. */
  static BigDecimal decimal(BigDecimal number) {
    return new BigDecimal(number.stripTrailingZeros().toPlainString());
  }
}
