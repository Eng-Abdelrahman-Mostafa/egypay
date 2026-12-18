<?php

declare(strict_types=1);

namespace Egypay\Crypt;

use Egypay\Exceptions\EgypayException;
use stdClass;

/**
 * PHP's `serialize()` format for the JSON values a setting holds: strings, integers, floats,
 * booleans, null and arrays (lists and maps).
 *
 * Unserializing is a parser of its own, never PHP's `unserialize()`: objects, custom classes and
 * references (`O:`, `C:`, `r:`, `R:`, `E:`) are refused, since unserializing them is how PHP
 * object injection works and a settings value never needs one.
 */
final class PhpSerializer
{
    private const MAX_DEPTH = 32;

    private string $bytes;

    private int $at = 0;

    private int $depth = 0;

    private function __construct(string $bytes, private bool $assoc)
    {
        $this->bytes = $bytes;
    }

    /**
     * Serialize a JSON-like value as PHP's `serialize()` would. A `stdClass` (a JSON object)
     * becomes an array with string keys.
     *
     * @throws EgypayException `config` for a value that has no PHP serialized form
     */
    public static function serialize(mixed $value): string
    {
        return match (true) {
            $value === null => 'N;',
            is_bool($value) => 'b:'.($value ? '1' : '0').';',
            is_int($value) => "i:{$value};",
            is_float($value) => 'd:'.self::float($value).';',
            is_string($value) => 's:'.strlen($value).":\"{$value}\";",
            $value instanceof stdClass => self::map(get_object_vars($value), true),
            is_array($value) => self::map($value, false),
            default => throw EgypayException::config(get_debug_type($value).' can\'t be serialized'),
        };
    }

    /** @param  array<int|string, mixed>  $entries */
    private static function map(array $entries, bool $stringKeys): string
    {
        $out = 'a:'.count($entries).':{';
        foreach ($entries as $key => $item) {
            $out .= is_int($key) && ! $stringKeys ? "i:{$key};" : self::serialize((string) $key);
            $out .= self::serialize($item);
        }

        return $out.'}';
    }

    /** A float as the shortest decimal that reads back the same, without an exponent. */
    private static function float(float $value): string
    {
        if (is_nan($value) || is_infinite($value)) {
            throw EgypayException::config("{$value} can't be serialized");
        }
        $text = var_export($value, true);
        if (preg_match('/^(-?)(\d+)(?:\.(\d+))?E([+-]\d+)$/i', $text, $match) === 1) {
            $digits = $match[2].$match[3];
            $point = strlen($match[2]) + (int) $match[4];
            if ($point <= 0) {
                $text = '0.'.str_repeat('0', -$point).$digits;
            } elseif ($point >= strlen($digits)) {
                $text = $digits.str_repeat('0', $point - strlen($digits));
            } else {
                $text = substr($digits, 0, $point).'.'.substr($digits, $point);
            }
            $text = $match[1].$text;
        }
        if (str_contains($text, '.')) {
            $text = rtrim(rtrim($text, '0'), '.');
        }

        return $text === '-0' ? '-0' : $text;
    }

    /**
     * Unserialize a PHP `serialize()` string holding a scalar or an array of scalars and arrays.
     * Arrays with the keys 0..n-1 in order become lists; others become maps (associative arrays,
     * or `stdClass` objects with `$assoc = false`).
     *
     * @throws EgypayException `config` for malformed input, trailing bytes, or an object
     */
    public static function unserialize(string $input, bool $assoc = true): mixed
    {
        $parser = new self($input, $assoc);
        $value = $parser->value();
        if ($parser->at !== strlen($parser->bytes)) {
            throw $parser->error('trailing data');
        }

        return $value;
    }

    private function error(string $what): EgypayException
    {
        return EgypayException::config("invalid PHP serialized value at byte {$this->at}: {$what}");
    }

    private function expect(string $byte): void
    {
        if (($this->bytes[$this->at] ?? null) !== $byte) {
            throw $this->error("expected `{$byte}`");
        }
        $this->at++;
    }

    private function until(string $end): string
    {
        $position = strpos($this->bytes, $end, $this->at);
        if ($position === false) {
            throw $this->error("missing `{$end}`");
        }
        $text = substr($this->bytes, $this->at, $position - $this->at);
        $this->at = $position + 1;
        if (! mb_check_encoding($text, 'UTF-8')) {
            throw $this->error('not UTF-8');
        }

        return $text;
    }

    private function integer(string $end): int
    {
        $text = $this->until($end);
        if (preg_match('/^([+-]?)0*(\d+)$/D', $text, $match) !== 1) {
            throw $this->error("`{$text}` is not an integer");
        }
        $digits = $match[2];
        $limit = $match[1] === '-' ? '9223372036854775808' : '9223372036854775807';
        if (strlen($digits) > 19 || (strlen($digits) === 19 && strcmp($digits, $limit) > 0)) {
            throw $this->error("`{$text}` is not an integer");
        }
        if ($match[1] === '-' && $digits === '9223372036854775808') {
            return PHP_INT_MIN;
        }

        return $match[1] === '-' ? -(int) $digits : (int) $digits;
    }

    private function value(): mixed
    {
        if ($this->at >= strlen($this->bytes)) {
            throw $this->error('unexpected end');
        }
        $tag = $this->bytes[$this->at];
        $this->at++;

        switch ($tag) {
            case 'N':
                $this->expect(';');

                return null;
            case 'b':
                $this->expect(':');

                return match ($this->integer(';')) {
                    0 => false,
                    1 => true,
                    default => throw $this->error('a boolean is 0 or 1'),
                };
            case 'i':
                $this->expect(':');

                return $this->integer(';');
            case 'd':
                $this->expect(':');
                $text = $this->until(';');
                if (preg_match('/^[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?$/D', $text) !== 1) {
                    throw $this->error("`{$text}` is not a float");
                }
                $float = (float) $text;
                if (is_infinite($float)) {
                    throw $this->error('a float that JSON can\'t hold');
                }

                return $float;
            case 's':
                $this->expect(':');
                $length = $this->integer(':');
                if ($length < 0) {
                    throw $this->error('negative string length');
                }
                $this->expect('"');
                if ($length > strlen($this->bytes) - $this->at) {
                    throw $this->error('string longer than the input');
                }
                $text = substr($this->bytes, $this->at, $length);
                if (! mb_check_encoding($text, 'UTF-8')) {
                    throw $this->error('string is not UTF-8');
                }
                $this->at += $length;
                $this->expect('"');
                $this->expect(';');

                return $text;
            case 'a':
                return $this->array();
            case 'O':
            case 'C':
            case 'r':
            case 'R':
            case 'E':
                throw $this->error('objects and references are refused');
            default:
                throw $this->error("unknown type `{$tag}`");
        }
    }

    private function array(): mixed
    {
        $this->depth++;
        if ($this->depth > self::MAX_DEPTH) {
            throw $this->error('nested too deeply');
        }
        $this->expect(':');
        $count = $this->integer(':');
        if ($count < 0) {
            throw $this->error('negative array length');
        }
        $this->expect('{');
        $keys = [];
        $values = [];
        for ($i = 0; $i < $count; $i++) {
            $key = $this->value();
            $keys[] = match (true) {
                is_int($key) => (string) $key,
                is_float($key) => self::float($key),
                is_string($key) => $key,
                default => throw $this->error('array keys are integers or strings'),
            };
            $values[] = $this->value();
        }
        $this->expect('}');
        $this->depth--;

        $isList = true;
        foreach ($keys as $index => $key) {
            if ($key !== (string) $index) {
                $isList = false;
                break;
            }
        }
        if ($isList) {
            return $values;
        }
        $map = $this->assoc ? [] : new stdClass;
        foreach ($keys as $index => $key) {
            if (is_array($map)) {
                $map[$key] = $values[$index];
            } else {
                $map->{$key} = $values[$index];
            }
        }

        return $map;
    }
}
