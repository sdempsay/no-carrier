/**
 * In-memory Aether adapters for first-slice records. Used by tests; no data
 * directory is required.
 */
@AetherStoreProviders(
        memory = {
            AgentDto.class,
            AgentCredentialDto.class,
            ChannelDto.class,
            MessageDto.class,
            ReadCursorDto.class,
            ArchiveAuditDto.class,
            AuditEntryDto.class,
            ChannelMembershipDto.class,
            PushSubscriptionDto.class
        })
package org.dempsay.agenthub.store.memory;

import org.dempsay.aether.store.gen.AetherStoreProviders;
import org.dempsay.agenthub.api.model.AgentCredentialDto;
import org.dempsay.agenthub.api.model.AgentDto;
import org.dempsay.agenthub.api.model.ArchiveAuditDto;
import org.dempsay.agenthub.api.model.AuditEntryDto;
import org.dempsay.agenthub.api.model.ChannelDto;
import org.dempsay.agenthub.api.model.ChannelMembershipDto;
import org.dempsay.agenthub.api.model.MessageDto;
import org.dempsay.agenthub.api.model.PushSubscriptionDto;
import org.dempsay.agenthub.api.model.ReadCursorDto;
