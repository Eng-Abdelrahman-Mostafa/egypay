<?php

declare(strict_types=1);

namespace Egypay\Routing;

/** Validation results: errors make the rules unusable, warnings are probably not what was meant. */
final class Report
{
    /**
     * @param  list<Diagnostic>  $errors
     * @param  list<Diagnostic>  $warnings
     */
    public function __construct(
        public array $errors = [],
        public array $warnings = [],
    ) {}

    public function isOk(): bool
    {
        return $this->errors === [];
    }

    /**
     * The error codes, sorted and unique.
     *
     * @return list<string>
     */
    public function errorCodes(): array
    {
        return self::codes($this->errors);
    }

    /**
     * The warning codes, sorted and unique.
     *
     * @return list<string>
     */
    public function warningCodes(): array
    {
        return self::codes($this->warnings);
    }

    public function error(string $code, ?string $rule, string $message): void
    {
        $this->errors[] = new Diagnostic($code, $rule, $message);
    }

    public function warning(string $code, ?string $rule, string $message): void
    {
        $this->warnings[] = new Diagnostic($code, $rule, $message);
    }

    /** @return array{errors: list<array<string, string>>, warnings: list<array<string, string>>} */
    public function toArray(): array
    {
        return [
            'errors' => array_map(fn (Diagnostic $d) => $d->toArray(), $this->errors),
            'warnings' => array_map(fn (Diagnostic $d) => $d->toArray(), $this->warnings),
        ];
    }

    /**
     * @param  list<Diagnostic>  $list
     * @return list<string>
     */
    private static function codes(array $list): array
    {
        return AttrValue::sorted(array_map(fn (Diagnostic $d) => $d->code, $list));
    }
}
