import { describe, expect, it } from 'vitest';
import en from '../i18n/locales/en.json';
import de from '../i18n/locales/de.json';
import { findHardcodedText, isProse } from './hardcodedText';

const sources = import.meta.glob(['../**/*.{ts,tsx}', '!../__tests__/**'], { query: '?raw', import: 'default', eager: true }) as Record<string, string>;

const flatten = (obj: Record<string, unknown>, prefix = ''): string[] =>
  Object.entries(obj).flatMap(([key, value]) =>
    value && typeof value === 'object' ? flatten(value as Record<string, unknown>, `${prefix}${key}.`) : [`${prefix}${key}`]);

const entries = (obj: object, prefix = ''): [string, string][] =>
  Object.entries(obj).flatMap(([key, value]) => value && typeof value === 'object' ? entries(value, `${prefix}${key}.`) : [[`${prefix}${key}`, String(value)] as [string, string]]);

const usedKeys = [...new Set(Object.values(sources).flatMap((code) =>
  // Calls, branches inside a call, and lookup tables that hold keys.
  [...code.matchAll(/(?:\bt\(\s*|\bt\([^()'"]*\? |' : |\w: )['"]([a-zA-Z]+\.[a-zA-Z0-9_.]+)['"]/g)].map((m) => m[1])
    .filter((key) => key.split('.')[0] in en)))];

describe('translations', () => {
  it('finds the keys used in the code', () => {
    expect(usedKeys.length).toBeGreaterThan(100);
  });

  it.each([['en', en], ['de', de]])('%s defines every key used in the code', (_, messages) => {
    const defined = new Set(flatten(messages));
    expect(usedKeys.filter((key) => !defined.has(key))).toEqual([]);
  });

  it('keys carry no stray punctuation', () => {
    expect(flatten(en).filter((key) => /[:\s]/.test(key))).toEqual([]);
  });

  it('both languages have the same keys with the same placeholders', () => {
    const placeholders = (messages: object) => Object.fromEntries(entries(messages).map(([key, value]) => [key, (value.match(/{{.*?}}/g) ?? []).sort()]));
    expect(placeholders(de)).toEqual(placeholders(en));
  });

  it('no component shows text that bypasses the translations', () => {
    const found = Object.entries(sources).filter(([file]) => file.endsWith('.tsx'))
      .flatMap(([file, code]) => findHardcodedText(file, code).map(({ line, text }) => `${file}:${line} ${text}`));
    expect(found).toEqual([]);
  });

  it('the detector finds text in every place it can appear, and leaves codes alone', () => {
    const code = `const typeLabels = { S3: 'Object storage' };
      const X = () => <div title="Close dialog">Hello world{busy ? 'Saving…' : t('common.save')}<code>dt.write(1)</code>
        <input placeholder="sensors/+/data" onChange={() => showToast(e.message ?? 'It failed')} />{\`Run \${id}\`}</div>;`;
    expect(findHardcodedText('x.tsx', code).map(({ text }) => text)).toEqual(['Object storage', 'Close dialog', 'Hello world', 'Saving…', 'It failed', 'Run …']);
    expect(['MQTT_BROKER', 'https://example.org/a b', 'device_id', 'e.g. sensorId', 'Grafana'].filter(isProse)).toEqual([]);
  });
});
