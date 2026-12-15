package com.linecorp.linesdk.internal.security.encryption

import java.security.GeneralSecurityException

/** Keystore confirmed that the alias does not exist, so records encrypted with it are unrecoverable. */
internal class KeyNotFoundException(alias: String) :
    GeneralSecurityException("Keystore key not found: $alias")
