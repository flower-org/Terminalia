package com.terminalia.tool;

import java.util.List;
import java.util.Map;

/** A tool a user may run, with the limits of each of their roles' permissions: a launch must fit one of them in full. */
public record ToolAccess(Tool tool, long version, List<Map<String, Limit>> permissions) {}
