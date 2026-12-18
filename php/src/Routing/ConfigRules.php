<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use Egypay\Tenancy\Owner;
use Throwable;

/**
 * Central rules from the configuration (`EGYPAY_ROUTING_RULES` as a document, or
 * `EGYPAY_ROUTING_RULES_PATH` naming a JSON file). A document that can't be read fails every
 * routed checkout (closed) instead of being ignored.
 */
final class ConfigRules implements RuleSource
{
    public function __construct(
        private readonly ?RuleSet $rules = null,
        private readonly ?string $error = null,
    ) {}

    /**
     * The rules a configuration value holds: a document (array or JSON text) or, failing that, a
     * file path.
     */
    public static function fromConfig(mixed $document, ?string $path = null): self
    {
        try {
            if ($document !== null && $document !== '' && $document !== []) {
                return new self(Documents::parse($document));
            }
            if ($path !== null && $path !== '') {
                $text = @file_get_contents($path);
                if ($text === false) {
                    return new self(null, "can't read `{$path}`");
                }

                return new self(Documents::parse($text));
            }
        } catch (Throwable $error) {
            return new self(null, $error->getMessage());
        }

        return new self;
    }

    public function layers(Owner $owner): array
    {
        if ($this->error !== null) {
            throw EgypayException::config("routing rules: {$this->error}");
        }

        return $this->rules !== null && $owner->isCentral() ? [RuleLayer::central('config', $this->rules)] : [];
    }

    public function name(): string
    {
        return 'config';
    }
}
