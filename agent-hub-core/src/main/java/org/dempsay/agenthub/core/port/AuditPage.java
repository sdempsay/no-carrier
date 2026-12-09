package org.dempsay.agenthub.core.port;

import java.util.List;

/**
 * One page of audit rows, newest first.
 *
 * @param entries rows in this page
 * @param nextBefore opaque cursor for the next older page, or null when this is the last page
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.0.0
 */
public record AuditPage(List<AuditLogEntry> entries, String nextBefore) {
}
