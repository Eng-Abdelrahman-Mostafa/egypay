<?php

declare(strict_types=1);

namespace Egypay\Gateway;

use Egypay\Support\Json;

/** Which currencies a gateway takes, its minimums and amount steps per currency (R77). */
final class CurrencyFacts
{
    /**
     * @param  list<string>|null  $currencies  null: any currency
     * @param  array<string, int>  $minimums
     * @param  array<string, int>  $granularity
     * @param  array<string, list<string>>  $methodCurrencies
     */
    public function __construct(
        public ?array $currencies = null,
        public array $minimums = [],
        public array $granularity = [],
        public array $methodCurrencies = [],
    ) {}

    /** @param  list<string>  $list */
    public static function currencies(array $list): self
    {
        return new self($list);
    }

    public function minimum(string $currency, int $minor): self
    {
        $this->minimums[$currency] = $minor;
        ksort($this->minimums);

        return $this;
    }

    public function step(string $currency, int $minor): self
    {
        $this->granularity[$currency] = $minor;
        ksort($this->granularity);

        return $this;
    }

    /** @param  list<string>  $currencies */
    public function methodIn(string $method, array $currencies): self
    {
        $this->methodCurrencies[$method] = $currencies;
        ksort($this->methodCurrencies);

        return $this;
    }

    /** @return array<string, mixed> */
    public function toArray(): array
    {
        return [
            'currencies' => $this->currencies,
            'minimums' => Json::map($this->minimums),
            'granularity' => Json::map($this->granularity),
            'method_currencies' => Json::map($this->methodCurrencies),
        ];
    }
}
