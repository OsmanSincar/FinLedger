package com.finledger.financial;

import java.util.UUID;

/** Supplied only by a trusted identity adapter. Never bind this to a request field. */
@FunctionalInterface
public interface CurrentPrincipal {
    UUID authenticatedUser();
}
