package com.orchestrix.tool;

import java.util.Set;

/**
 * Which values of a call are written to the audit trail, next to the tool's name and version.
 * Everything else, such as message texts, stays out of it. Audited values are kept in the audit row
 * only; they are not part of the Kafka event.
 *
 * @param params  written before the tool runs, so they are known even if the worker dies
 * @param outputs written when the tool succeeds
 */
public record ToolAudit(Set<String> params, Set<String> outputs) {

    public static final ToolAudit NONE = new ToolAudit(Set.of(), Set.of());

    public static ToolAudit ofParams(String... names) {
        return new ToolAudit(Set.of(names), Set.of());
    }

    public ToolAudit andOutputs(String... names) {
        return new ToolAudit(params, Set.of(names));
    }
}
