<?php

declare(strict_types=1);

namespace Egypay\Routing;

use stdClass;

/** The routing decision: candidates in order, what was dropped and why, and the trace. */
final class Decision
{
    /**
     * @param  string|null  $routeRule  the matched route rule (null: the default route)
     * @param  list<string>  $constraints  matched constraints
     * @param  list<Candidate>  $candidates  usable gateways
     * @param  list<Candidate>  $dropped  gateways considered and dropped
     * @param  string|null  $error  `no_gateway` when no route candidate is usable
     * @param  list<string>  $tags
     * @param  list<TraceStep>  $steps
     */
    public function __construct(
        public string $rulesHash,
        public ?string $routeRule = null,
        public array $constraints = [],
        public array $candidates = [],
        public array $dropped = [],
        public bool $fallbackUsed = false,
        public ?string $error = null,
        public bool $countrySensitive = false,
        public array $tags = [],
        public CountryResolution $country = new CountryResolution,
        public stdClass $context = new stdClass,
        public array $steps = [],
        public bool $legacy = false,
    ) {}

    /**
     * The candidates a routed checkout tries, in order.
     *
     * @return list<Candidate>
     */
    public function route(): array
    {
        return array_values(array_filter($this->candidates, fn (Candidate $candidate) => $candidate->role === Role::Route));
    }

    /** The candidate for `$gateway`. */
    public function candidate(string $gateway): ?Candidate
    {
        foreach ($this->candidates as $candidate) {
            if ($candidate->gateway === $gateway) {
                return $candidate;
            }
        }

        return null;
    }

    /**
     * The trace as JSON values.
     *
     * @return array<string, mixed>
     */
    public function trace(): array
    {
        return [
            'rules_hash' => $this->rulesHash,
            'context' => $this->context,
            'country_resolution' => $this->country->toArray(),
            'steps' => array_map(fn (TraceStep $step) => $step->toArray(), $this->steps),
            'route' => ['rule' => $this->routeRule, 'fallback_used' => $this->fallbackUsed],
            'candidates' => array_map(fn (Candidate $candidate) => $candidate->toArray(), $this->candidates),
            'dropped' => array_map(fn (Candidate $candidate) => $candidate->toArray(), $this->dropped),
            'error' => $this->error,
        ];
    }
}
