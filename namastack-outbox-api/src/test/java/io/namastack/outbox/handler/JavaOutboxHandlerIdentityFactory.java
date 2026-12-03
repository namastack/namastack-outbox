package io.namastack.outbox.handler;

import java.util.Set;

/** Creates handler identities through constructors exposed to Java callers. */
final class JavaOutboxHandlerIdentityFactory {

    private JavaOutboxHandlerIdentityFactory() {}

    static OutboxHandlerIdentity withDefaults() {
        return new OutboxHandlerIdentity();
    }

    static OutboxHandlerIdentity copyWithIdAndAliases(OutboxHandlerIdentity identity) {
        return identity.copy("orders", Set.of("legacy-orders"));
    }

    static OutboxHandlerIdentity withId(String id) {
        return new OutboxHandlerIdentity(id);
    }
}
