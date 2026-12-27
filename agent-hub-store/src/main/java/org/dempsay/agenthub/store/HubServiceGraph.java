package org.dempsay.agenthub.store;

import org.dempsay.agenthub.core.port.AgentLifecyclePort;
import org.dempsay.agenthub.core.port.AgentRegistryPort;
import org.dempsay.agenthub.core.port.ArchivePort;
import org.dempsay.agenthub.core.port.AuditPort;
import org.dempsay.agenthub.core.port.AuthorizationPort;
import org.dempsay.agenthub.core.port.BearerAuthPort;
import org.dempsay.agenthub.core.port.BootstrapCredentialPort;
import org.dempsay.agenthub.core.port.ChannelAccessPort;
import org.dempsay.agenthub.core.port.ChannelMembershipPort;
import org.dempsay.agenthub.core.port.ChannelPort;
import org.dempsay.agenthub.core.port.CredentialServicePort;
import org.dempsay.agenthub.core.port.MessagePort;
import org.dempsay.agenthub.core.port.NotificationPort;
import org.dempsay.agenthub.core.port.PushSubscriptionPort;
import org.dempsay.agenthub.core.port.ReadCursorPort;
import org.dempsay.agenthub.core.port.WakeSettingsPort;

/**
 * The core service ports wired to a concrete store.
 *
 * <p>This is the composition root's result. Both the server and the command-line
 * adapter obtain their ports here, so the two cannot disagree about which store backs
 * a service or how credentials get hashed.
 *
 * @param agents agent registry
 * @param credentials credential lifecycle
 * @param channels channel operations
 * @param messages message operations
 * @param auth bearer authentication
 * @param authorization authorization decisions
 * @param notifications wake-up sink handed to the message service
 * @param bootstrap first-start administrator bootstrap
 * @param wakeSettings per-agent wake URLs and the board-wide debounce delay
 * @param readCursors per-(agent, channel) read cursors and unread sweeps
 * @param archive channel archiving, summaries, and pins
 * @param audit append-only audit log of administrative and destructive actions
 * @param channelAccess current-state channel access checks
 * @param lifecycle suspend, revoke, and restore of agents, credential revocation, and the agent inventory
 * @param memberships private-channel membership
 * @param pushSubscriptions Web Push subscriptions and per-type preferences
 * @author Shawn Dempsay {@literal <shawn@dempsay.org>}
 * @since 1.1.0
 */
public record HubServiceGraph(
        AgentRegistryPort agents,
        CredentialServicePort credentials,
        ChannelPort channels,
        MessagePort messages,
        BearerAuthPort auth,
        AuthorizationPort authorization,
        NotificationPort notifications,
        BootstrapCredentialPort bootstrap,
        WakeSettingsPort wakeSettings,
        ReadCursorPort readCursors,
        ArchivePort archive,
        AuditPort audit,
        ChannelAccessPort channelAccess,
        AgentLifecyclePort lifecycle,
        ChannelMembershipPort memberships,
        PushSubscriptionPort pushSubscriptions) {
}