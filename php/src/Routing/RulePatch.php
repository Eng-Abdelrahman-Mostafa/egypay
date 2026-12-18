<?php

declare(strict_types=1);

namespace Egypay\Routing;

use stdClass;

/** A tenant's switch for an inherited rule: `{"id": "x", "enabled": false}`. */
final class RulePatch
{
    public function __construct(public string $id, public bool $enabled) {}

    public static function decode(mixed $value, string $what): self
    {
        $fields = Decoder::object($value, $what, ['id', 'enabled']);
        $id = Decoder::string(Decoder::required($fields, 'id', $what), "{$what}.id");
        $enabled = Decoder::required($fields, 'enabled', $what);
        if (! is_bool($enabled)) {
            throw Decoder::fail("{$what}.enabled must be a boolean");
        }

        return new self($id, $enabled);
    }

    public function toValue(): stdClass
    {
        return (object) ['id' => $this->id, 'enabled' => $this->enabled];
    }
}
