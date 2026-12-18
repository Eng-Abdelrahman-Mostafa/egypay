<?php

declare(strict_types=1);

namespace Egypay\Settings;

/** How a settings property is stored and which part of a driver config it fills. */
enum CredentialKind: string
{
    /** A driver option, plain text. */
    case Option = 'option';
    /** A driver secret, plain text. */
    case Secret = 'secret';
    /** A driver secret encrypted with `Crypt::encrypt` / `Crypt::encryptString`. */
    case Encrypted = 'encrypted';
    /** A driver secret, decrypted when it is a `Crypt` envelope and used as is otherwise. */
    case MaybeEncrypted = 'maybe_encrypted';
}
