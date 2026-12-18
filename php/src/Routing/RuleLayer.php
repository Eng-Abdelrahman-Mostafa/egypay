<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Tenancy\Owner;

/** The rules one source holds for one owner. */
final class RuleLayer
{
    /**
     * @param  string  $source  the source's name (`code`, `config`, `settings`, `database`)
     * @param  bool  $locked  every rule in it is locked and tenants can't add rules (central only)
     */
    public function __construct(
        public LayerOwner $owner,
        public string $source,
        public RuleSet $rules,
        public bool $locked = false,
    ) {}

    public static function central(string $source, RuleSet $rules): self
    {
        return new self(LayerOwner::Central, $source, $rules);
    }

    public static function tenant(string $source, RuleSet $rules): self
    {
        return new self(LayerOwner::Tenant, $source, $rules);
    }

    /** A central layer for the central owner, a tenant layer otherwise. */
    public static function for(Owner $owner, string $source, RuleSet $rules): self
    {
        return $owner->isCentral() ? self::central($source, $rules) : self::tenant($source, $rules);
    }

    /** Lock the whole layer. */
    public function lock(): self
    {
        $this->locked = true;

        return $this;
    }

    /**
     * Read `{"owner", "source", "rules", "locked"?}` (the rules' types only, as stored).
     */
    public static function decode(mixed $value): self
    {
        $value = Decoder::value($value);
        $fields = Decoder::object($value, 'the rule layer');
        $owner = Action::enum(LayerOwner::class, Decoder::required($fields, 'owner', 'the rule layer'), 'owner');

        return new self(
            $owner,
            Decoder::string(Decoder::required($fields, 'source', 'the rule layer'), 'source'),
            RuleSet::decode(Decoder::required($fields, 'rules', 'the rule layer')),
            Decoder::bool($fields, 'locked', false, 'the rule layer'),
        );
    }
}
