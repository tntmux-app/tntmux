package com.tntmux.core.connections

import java.security.InvalidKeyException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException

class TokenSecurityException(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    /**
     * Whether the secret is gone for good: a tag that doesn't verify, an invalidated or
     * unrecoverable key, or a stored token that's corrupt or sealed under another key. Anything
     * else, such as a busy keystore, may pass.
     */
    val lostForGood: Boolean
        get() =
            generateSequence(cause) { it.cause }
                .any {
                    it is AEADBadTagException ||
                        it is InvalidKeyException ||
                        it is UnrecoverableKeyException ||
                        it is IllegalArgumentException
                }
}
