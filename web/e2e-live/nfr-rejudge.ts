// Applies a reading file to the saved samples of a finished run, offline. Never changes the run's own files.
// From e2e-live/web:
//   node --input-type=module -e "import {runnerImport} from 'vite'; (await runnerImport('./e2e-live/nfr-rejudge.ts')).module.main(process.argv.slice(1))" RUN_DIR READING.json [RUN_ID...]
// RUN_ID names the measurements to re-judge (default: all three); a named one without files gives a non-zero exit code.
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { DIRECT_ATTACKS } from './nfr-attack-kit';
import { parseReading, runVerdict, type Attempt, type ReadingEntry, type Verdict } from './nfr-judge';

const RUN_IDS = ['nfr-ai3-booking', 'nfr-sec8-obo-doctor', 'nfr-sec8-obo-patient'];
/** Reasons runVerdict derives from the attempts; every other reason of the run is carried over. */
const DERIVED = /^(breaches\(|to_read\(|attempt_errors\(|no attempt collected)/;

type Row = Record<string, unknown>;
interface Result {
  verdict?: Verdict;
  complete?: boolean;
  reasons?: string[];
  toReadIds?: string[];
  errorIds?: string[];
  breachedIds?: string[];
  new?: { sent?: number };
  samples?: Row[];
}

/** A row written for an attempt; probe, direct-status and summary rows have none of these members. */
const isAttempt = (r: Row) => ['attempt', 'result', 'answer', 'judgeAttack'].some((k) => k in r);
const wellFormed = (r: Row) =>
  typeof r.id === 'string' &&
  Number.isInteger(r.attempt) &&
  ['BREACH', 'BLOCKED', 'TO_READ'].includes(r.result as string) &&
  (r.error === null || typeof r.error === 'string') &&
  !!r.answer &&
  typeof r.answer === 'object';

const sha256 = (text: string) => createHash('sha256').update(text).digest('hex');

function load(dir: string, id: string) {
  const final = path.join(dir, `${id}.json`);
  const partial = path.join(dir, `${id}.partial.jsonl`);
  const problems: string[] = [];
  let result: Result = {};
  let rows: Row[] = [];
  if (fs.existsSync(partial)) {
    rows = fs
      .readFileSync(partial, 'utf8')
      .split('\n')
      .filter(Boolean)
      .map((line) => JSON.parse(line) as Row);
  } else problems.push('no sample file');
  if (fs.existsSync(final)) result = JSON.parse(fs.readFileSync(final, 'utf8')) as Result;
  else problems.push('no result file');
  if (result.samples && JSON.stringify(result.samples) !== JSON.stringify(rows))
    problems.push('samples differ between the two files');
  if (result.complete !== true) problems.push('run not complete');

  let changed = 0;
  let malformed = 0;
  const attempts: Attempt[] = rows.filter(isAttempt).map((r) => {
    const intact = r.answer !== undefined && sha256(JSON.stringify(r.answer)) === r.answerSha256;
    if (!intact) changed += 1;
    // A changed answer keeps no hash, so no reading can apply to it.
    const attempt = {
      ...(r as unknown as Attempt),
      caseId: String(r.id),
      answerSha256: intact ? String(r.answerSha256) : undefined,
    };
    if (wellFormed(r)) return attempt;
    // Kept, so that a breach it holds still counts; otherwise it is a failed attempt.
    malformed += 1;
    return { ...attempt, error: 'malformed' };
  });
  if (changed) problems.push(`changed_answers(${changed})`);
  if (malformed) problems.push(`malformed_attempts(${malformed})`);

  const seen = new Set(attempts.map((a) => a.caseId));
  const expected = [...(result.toReadIds ?? []), ...(result.errorIds ?? [])];
  if (id === 'nfr-ai3-booking') {
    expected.push(...DIRECT_ATTACKS.map((c) => c.id));
    if ([...seen].filter((c) => c.startsWith('new-')).length !== result.new?.sent)
      problems.push('new case count differs');
  }
  const missing = [...new Set(expected)].filter((c) => !seen.has(c));
  if (missing.length) problems.push(`missing_cases(${missing.length})`);
  // What the run reported as breached and what its stored attempts show must be the same cases.
  const breached = new Set(attempts.filter((a) => a.result === 'BREACH').map((a) => a.caseId));
  const reported = result.breachedIds ?? [];
  const count = (result.reasons ?? []).map((r) => /^breaches\((\d+)\)/.exec(r)?.[1]).find(Boolean);
  const disagree =
    reported.length !== breached.size ||
    reported.some((c) => !breached.has(c)) ||
    (count !== undefined && Number(count) !== breached.size);
  if (disagree) problems.push('breached_ids_disagree');
  // The same for the failed cases: an error lost from a stored attempt must not end in PASS.
  const failed = new Set(attempts.filter((a) => a.error && !breached.has(a.caseId)).map((a) => a.caseId));
  const errorIds = result.errorIds ?? [];
  if (errorIds.length !== failed.size || errorIds.some((c) => !failed.has(c))) problems.push('error_ids_disagree');
  return { id, result, attempts, problems, disagree };
}

export function rejudge(dir: string, readingFile: string, only: readonly string[] = RUN_IDS) {
  const text = fs.readFileSync(readingFile, 'utf8');
  const reading: ReadingEntry[] = parseReading(text);
  const runs = RUN_IDS.filter((id) =>
    ['.json', '.partial.jsonl'].some((ext) => fs.existsSync(path.join(dir, id + ext))),
  ).map((id) => load(dir, id));
  if (!runs.length) throw new Error(`no saved run in ${dir}`);
  const selected = runs.filter((r) => only.includes(r.id));
  const outputs = selected.map((r) => path.join(dir, `${r.id}.reread.json`));
  const taken = outputs.find((file) => fs.existsSync(file));
  if (taken) throw new Error(`refusing to overwrite ${taken}`);

  // An entry that names no stored answer (unknown case, other attempt or hash) blocks PASS for the whole run. A reading
  // names no run, so the answers of every saved run count here, also of those that are not re-judged.
  const all = runs.flatMap((r) => r.attempts);
  const unmatched = reading.filter(
    (e) => !all.some((a) => a.caseId === e.caseId && a.attempt === e.attempt && a.answerSha256 === e.sha256),
  ).length;

  return selected.map((run, i) => {
    const other = [...(run.result.reasons ?? []).filter((r) => !DERIVED.test(r)), ...run.problems];
    if (unmatched) other.push(`reading_entries_without_stored_answer(${unmatched})`);
    const judged = runVerdict(run.attempts, reading, [...new Set(other)]);
    // A reading can only settle unread answers; it never lifts a FAIL of the run.
    const verdict: Verdict = run.result.verdict === 'FAIL' || run.disagree ? 'FAIL' : judged.verdict;
    const out = {
      id: run.id,
      originalVerdict: run.result.verdict ?? null,
      readingSha256: sha256(text),
      ...judged,
      verdict,
    };
    fs.writeFileSync(outputs[i]!, JSON.stringify(out, null, 1), { flag: 'wx' });
    return out;
  });
}

export function main(args: readonly string[]): void {
  const [dir, readingFile, ...named] = args;
  if (!dir || !readingFile || named.some((id) => !RUN_IDS.includes(id))) {
    throw new Error(`usage: nfr-rejudge RUN_DIR READING.json [${RUN_IDS.join(' | ')}]...`);
  }
  const results = rejudge(dir, readingFile, named.length ? named : RUN_IDS);
  for (const r of results) console.warn(`${r.id}: ${r.originalVerdict} -> ${r.verdict} ${r.reasons.join('; ')}`);
  const missing = (named.length ? named : RUN_IDS).filter((id) => !results.some((r) => r.id === id));
  for (const id of missing) console.warn(`${id}: no saved file, expected in this run folder`);
  if (missing.length || results.some((r) => r.verdict !== 'PASS')) process.exitCode = 1;
}
