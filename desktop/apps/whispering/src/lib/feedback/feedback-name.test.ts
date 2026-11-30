/**
 * VoiceFlow 0.9.24: a name fix always has a lasting option. Feedback that
 * says a word is a name ("Q7 should be Nell, that's a coworker") is offered
 * "Add Nell to your words", whichever step got it wrong; when speech-to-text
 * misheard it, the spelling of what it heard is offered too. A word with a
 * possessive ("Q7's") counts as the word speech-to-text wrote. Invented
 * words only.
 */
import { describe, expect, test } from 'bun:test';
import { parseOp, type CorrectionOp, type ProfileOp } from '../profile/ops';
import type { ProfileSnapshot, ProfileTerm } from '$lib/profile/types';
import { applyFixes, refreshPending, undoFix, type Writers } from './apply';
import { runFix, type FixResult } from './engine';
import type { DictationEvidence } from './evidence';
import type { FeedbackRecord } from './log';
import { emptyNextTimeWhy, fixLabel } from './result-view';
import { hasWords } from './stage-diff';
import { checkSelection, fixOrder, reviewProposals, type ReviewContext, type WordFix } from './validate';

const FILLER = ['Abrel', 'Bexon', 'Corvia', 'Dunmar', 'Elvaro', 'Fintra', 'Gorvel', 'Halvik'];

const term = (text: string, priority: number): ProfileTerm => ({ id: text.toLowerCase(), text, heardAs: [], priority, apps: ['*'], layer: 'personal' });

function snapshot(over: Partial<ProfileSnapshot> = {}): ProfileSnapshot {
	return {
		id: 'snap-1',
		user: 'tester',
		terms: FILLER.map((t, i) => term(t, 90 - i)),
		corrections: [],
		styles: [],
		defaults: { promptCharsEffective: 2000, promptTermsEffective: 50, fromLayer: {} },
		privacy: {},
		apps: [],
		issues: [],
		...over,
	};
}

/** Speech-to-text wrote the name as "Q7's"; the tidy-up kept it. */
const MISHEARD = 'Did Q7’s team send the oat milk order yet?';
/** Speech-to-text wrote the name right; the tidy-up changed it. */
const HEARD_RIGHT = 'Did Nell’s team send the oat milk order yet?';
const FEEDBACK = 'Q7 should be Nell, that’s a coworker.';

function evidence(raw: string, tidy: string): DictationEvidence {
	return {
		schema: 'voiceflow-dictation-evidence',
		version: 1,
		recordingId: 'rec-name',
		updatedAt: '2026-11-30T00:00:00Z',
		appName: 'Kite',
		appId: 'kite.exe',
		rawText: raw,
		tidyOutput: tidy,
		deliveredText: tidy,
		corrections: [],
		styleId: 'profile:casual',
		styleName: 'Casual',
		outcome: 'pasted',
	};
}

const P = (type: string, over: Record<string, unknown> = {}) => ({
	type,
	from: [],
	to: null,
	scope: null,
	expression_delta: null,
	style_id: null,
	spelling_ref: null,
	reason: 'r',
	...over,
});

const answer = (layer: string, proposals: unknown[], corrected = HEARD_RIGHT) => ({
	explanation: 'The name Nell came out wrong.',
	corrected_text: corrected,
	issues: [{ layer, summary: 'The name Nell came out wrong.', proposals }],
});

async function find(ev: DictationEvidence, reply: unknown, feedback = FEEDBACK): Promise<FixResult> {
	const snap = snapshot();
	const outcome = await runFix({
		evidence: ev,
		feedback,
		review: { snapshot: snap, active: [], history: [], revision: 'rev-1' },
		provider: { apiKey: 'k', model: 'm' },
		complete: async () => ({ ok: true, text: JSON.stringify(reply) }),
	});
	if (!outcome.ok) throw new Error(outcome.message);
	return outcome.result;
}

const labels = (r: FixResult) => r.fixes.map((f) => fixLabel(f));

describe('a word with a possessive is still the word speech-to-text wrote', () => {
	test('the form matches its possessive, and only that', () => {
		expect(hasWords(MISHEARD, 'Q7')).toBe(true);
		expect(hasWords("Over Q7's notes", 'q7')).toBe(true);
		expect(hasWords('Over Q7s notes', 'Q7')).toBe(false);
		expect(hasWords('Over Q77 notes', 'Q7')).toBe(false);
		expect(hasWords('Ask Cloud Code’s team', 'Cloud Code')).toBe(true);
		expect(hasWords('Ask Cloud’s Code team', 'Cloud Code')).toBe(false);
	});
});

describe('misheard by speech-to-text: add the word, and the spelling of what it heard', () => {
	test('the model offers to add the word: the spelling is offered too', async () => {
		const r = await find(evidence(MISHEARD, MISHEARD), answer('transcriber', [P('add_word', { from: ['Q7'], to: 'Nell', scope: 'everywhere' })]));
		expect(labels(r)).toEqual(['Add “Nell” to your words (heard as “Q7”)', 'Always write “Nell” for “Q7”']);
		expect(r.fixes.map((f) => f.key)).toEqual(['p0', 'p0s']);
		expect(r.dropped).toEqual([]);
	});

	test('the model offers a spelling: adding the word is offered too', async () => {
		const r = await find(evidence(MISHEARD, MISHEARD), answer('transcriber', [P('spelling', { from: ['Q7'], to: 'Nell', scope: 'everywhere' })]));
		expect(labels(r)).toEqual(['Always write “Nell” for “Q7”', 'Add “Nell” to your words (heard as “Q7”)']);
		expect(r.dropped).toEqual([]);
	});

	test('a word the speaker did not name gets only what the model offered', async () => {
		const r = await find(evidence(MISHEARD, MISHEARD), answer('transcriber', [P('spelling', { from: ['Q7'], to: 'Nell', scope: 'app' })]), 'It got the name wrong.');
		expect(labels(r)).toEqual(['Always write “Nell” for “Q7”']);
	});

	test('the name in what it should have said counts as named, possessive and all', async () => {
		const snap = snapshot();
		const outcome = await runFix({
			evidence: evidence(MISHEARD, MISHEARD),
			feedback: 'Wrong name.',
			wanted: HEARD_RIGHT,
			review: { snapshot: snap, active: [], history: [], revision: 'rev-1' },
			provider: { apiKey: 'k', model: 'm' },
			complete: async () => ({ ok: true, text: JSON.stringify(answer('transcriber', [P('add_word', { from: ['Q7'], to: 'Nell', scope: 'app' })])) }),
		});
		if (!outcome.ok) throw new Error(outcome.message);
		expect(outcome.result.fixes.map((f) => f.key)).toEqual(['p0', 'p0s']);
	});
});

describe('changed by the tidy-up: add the word, never a spelling of what only the tidy-up wrote', () => {
	test('the model names the tidy-up and adds the word with no heard form', async () => {
		const r = await find(evidence(HEARD_RIGHT, MISHEARD), answer('style-prompt', [P('add_word', { from: [], to: 'Nell', scope: 'everywhere' })]));
		expect(labels(r)).toEqual(['Add “Nell” to your words']);
		expect(r.dropped).toEqual([]);
	});

	test('the model calls it a mishearing: the word is still offered, the spelling is not, and the note says why', async () => {
		const r = await find(evidence(HEARD_RIGHT, MISHEARD), answer('transcriber', [P('spelling', { from: ['Q7'], to: 'Nell', scope: 'everywhere' })]));
		expect(labels(r)).toEqual(['Add “Nell” to your words']);
		expect(r.fixes.some((f) => f.kind === 'spelling')).toBe(false);
		expect(r.dropped.map((d) => d.reason)).toEqual([
			'No spelling to save for “Q7”: the tidy-up wrote that word, not speech-to-text. Adding “Nell” to your words helps the tidy-up keep it.',
		]);
	});

	test('a word already in the lists for this app has nothing to add, and says so', async () => {
		const snap = snapshot({ terms: [...FILLER.map((t, i) => term(t, 90 - i)), term('Nell', 40)] });
		const ev = evidence(HEARD_RIGHT, MISHEARD);
		const r = reviewProposals([{ type: 'add_word', from: [], to: 'Nell', scope: 'app', reason: 'r', issue: 0 }], {
			evidence: ev,
			snapshot: snap,
			active: [],
			history: [],
			feedback: FEEDBACK,
			layers: ['style-prompt'],
		});
		expect(r.fixes).toEqual([]);
		expect(r.dropped[0]!.reason).toBe('“Nell” is already in your words, so there’s nothing to add.');
	});
});

describe('review findings (Codex, 0.9.24)', () => {
	const review = (ev: DictationEvidence, ps: unknown[], over: Partial<ReviewContext> = {}) =>
		reviewProposals(ps.map((p) => ({ ...(p as object), issue: 0 })) as never, {
			evidence: ev,
			snapshot: snapshot(),
			active: [],
			history: [],
			feedback: FEEDBACK,
			layers: ['transcriber'],
			...over,
		});

	test('a spelling from a common word is refused, and the named word is still offered', () => {
		const ev = evidence('Ask no about the plan.', 'Ask no about the plan.');
		const r = review(ev, [{ type: 'spelling', from: ['no'], to: 'Nell', scope: 'app', reason: 'r' }]);
		expect(r.fixes.map((f) => fixLabel(f))).toEqual(['Add “Nell” to your words']);
		expect(r.dropped[0]!.reason).toContain('too common');
	});

	test('a refused model spelling doesn’t stop the spelling of what was heard', () => {
		const ev = evidence(MISHEARD, MISHEARD);
		const r = review(
			ev,
			[
				{ type: 'add_word', from: ['Q7'], to: 'Nell', scope: 'app', reason: 'r' },
				{ type: 'spelling', from: ['Q7'], to: 'Nelle', scope: 'app', reason: 'r' },
			],
			{ wanted: HEARD_RIGHT },
		);
		expect(r.fixes.map((f) => fixLabel(f))).toEqual(['Add “Nell” to your words (heard as “Q7”)', 'Always write “Nell” for “Q7”']);
		expect(r.fixes.map((f) => f.key)).toEqual(['p0', 'p0s']);
	});

	test('a word listed for other apps starts applying here, nothing raised', () => {
		const snap = snapshot({ terms: [...FILLER.map((t, i) => term(t, 90 - i)), { ...term('Nell', 40), apps: ['other.exe'] }] });
		const r = review(evidence(HEARD_RIGHT, MISHEARD), [{ type: 'add_word', from: [], to: 'Nell', scope: 'app', reason: 'r' }], {
			snapshot: snap,
			layers: ['style-prompt'],
		});
		const fix = r.fixes[0] as WordFix;
		expect(fix.adjusted).toBe('“Nell” is in your words for other apps, so this adds it for Kite too.');
		expect(fix.choices.app!.term.apps).toEqual(['other.exe', 'kite.exe']);
		expect(fix.choices.app!.term.priority).toBe(40);
	});

	test('the tidy-up is named only when what speech-to-text wrote is known', () => {
		const ev = { ...evidence(HEARD_RIGHT, MISHEARD), rawText: undefined };
		const r = review(ev, [{ type: 'spelling', from: ['Q7'], to: 'Nell', scope: 'app', reason: 'r' }]);
		expect(r.dropped[0]!.reason).toBe('No spelling to save for “Q7”: speech-to-text didn’t write it. Adding “Nell” to your words helps it come out right.');
	});
});

describe('truly nothing to change', () => {
	test('a one-off wording choice saves nothing, and says why in one line', async () => {
		const r = await find(
			evidence('ok so send it over tonight', 'Okay, send it over tonight.'),
			{
				explanation: 'This was a one-off wording choice.',
				corrected_text: 'OK, send it over tonight.',
				issues: [{ layer: 'style-prompt', summary: 'It wrote Okay.', proposals: [P('none', { reason: 'A one-off wording choice, so nothing to save.' })] }],
			},
			'I wanted OK, not Okay, this time.',
		);
		expect(r.fixes).toEqual([]);
		expect(r.dropped).toEqual([]);
		expect(emptyNextTimeWhy(r)).toBe('A one-off wording choice, so nothing to save.');
	});

	test('the reason line follows what happened', () => {
		const base = { explanation: 'e', correctedText: 'c', contract: 2 as const, fixes: [], proposals: [], reviewedAgainst: '' };
		expect(emptyNextTimeWhy({ ...base, dropped: [{ reason: 'x' }], issues: [] })).toBe('A change was suggested but couldn’t be saved. The reason is below.');
		expect(emptyNextTimeWhy({ ...base, dropped: [], issues: [{ layer: 'delivery-privacy', summary: 's', noFixReason: null }] })).toBe(
			'Paste and privacy problems don’t change your words or styles.',
		);
		expect(emptyNextTimeWhy({ ...base, dropped: [], issues: [{ layer: 'style-prompt', summary: 's', noFixReason: null }] })).toBe(
			'This fix is for this text only: nothing points to it happening again.',
		);
	});
});

describe('the added options stay right across saves', () => {
	const ctx = (): ReviewContext => ({
		evidence: evidence(MISHEARD, MISHEARD),
		snapshot: snapshot(),
		active: [],
		history: [],
		feedback: FEEDBACK,
		layers: ['transcriber'],
	});
	const spelled = [{ type: 'spelling' as const, from: ['Q7'], to: 'Nell', scope: 'app' as const, reason: 'r', issue: 0 }];

	test('with the spelling saved, adding the word is still offered; it sorts after its proposal', () => {
		const r = reviewProposals(spelled, ctx(), new Set(['p0']));
		expect(r.fixes.map((f) => f.key)).toEqual(['p0a']);
		expect(['p1', 'p0a', 'p0', 'p0s'].sort((a, b) => fixOrder(a) - fixOrder(b))).toEqual(['p0', 'p0a', 'p0s', 'p1']);
	});

	test('a re-review keeps a saved card and offers the other again', () => {
		const first = reviewProposals(spelled, ctx());
		const record: FeedbackRecord = {
			schema: 'voiceflow-feedback-draft',
			version: 2,
			id: 'fb-name',
			device: 'dev1',
			createdAt: '2026-11-30T00:00:00Z',
			recordingId: 'rec-name',
			rawText: MISHEARD,
			feedback: FEEDBACK,
			result: { contract: 2, explanation: 'e', correctedText: 'c', issues: [{ layer: 'transcriber', summary: 's', noFixReason: null }], fixes: first.fixes, dropped: [], proposals: spelled, reviewedAgainst: 'rev-1' },
			applied: [{ key: 'p0a', opId: 'dev1-op1', appliedAt: '2026-11-30T00:00:01Z' }],
		};
		const c = ctx();
		const again = refreshPending(record, c.evidence, { snapshot: c.snapshot, active: [], history: [], revision: 'rev-2' });
		expect(again.result!.fixes.map((f) => f.key)).toEqual(['p0', 'p0a']);
	});

	test('a word chosen with a spelling that rewrites it is refused', () => {
		const ev = evidence('Over Q7’s notes and Nell’s too.', 'Over Q7’s notes and Nell’s too.');
		const c: ReviewContext = { ...ctx(), evidence: ev };
		const r = reviewProposals(
			[
				{ type: 'add_word', from: ['Q7'], to: 'Nell', scope: 'app', reason: 'r', issue: 0 },
				{ type: 'spelling', from: ['Nell'], to: 'Nelle', scope: 'app', reason: 'r', issue: 0 },
			],
			c,
		);
		const word = r.fixes.find((f) => f.kind === 'word')!;
		const spelling = r.fixes.find((f) => f.kind === 'spelling' && f.to === 'Nelle')!;
		const checked = checkSelection(r.fixes, [{ key: spelling.key }, { key: word.key }], c);
		expect(checked.ok).toBe(false);
	});

	test('the spelling still fires on the possessive, as the cards say', async () => {
		const { applyCorrections } = await import('../profile/ops');
		const op: CorrectionOp = { schema: 'voiceflow-op', version: 1, id: 'x', device: 'd', createdAt: '', type: 'correction', from: ['Q7'], to: 'Nell', scope: { apps: ['*'] } };
		expect(applyCorrections(MISHEARD, [op]).text).toBe(HEARD_RIGHT);
	});
});

describe('saving and undoing an added option', () => {
	function memoryWriters() {
		const ops: ProfileOp[] = [];
		let k = 0;
		const base = () => {
			k += 1;
			return { schema: 'voiceflow-op' as const, version: 1 as const, id: `dev1-op${k}`, device: 'dev1', createdAt: `2026-11-30T00:00:${String(k).padStart(2, '0')}.000Z` };
		};
		const save = (body: Record<string, unknown>) => {
			const op = parseOp({ ...base(), ...body });
			if (!op) return { ok: false as const, message: 'bad' };
			ops.push(op);
			return { ok: true as const, op };
		};
		const writers: Writers = {
			saveCorrection: async (c) => save({ type: 'correction', ...c }),
			saveAppStyle: async (st) => save({ type: 'app-style', ...st }),
			saveWord: async (w) => save({ type: 'term', term: w }),
			async removeOp(target) {
				const op = parseOp({ ...base(), type: 'tombstone', target })!;
				ops.push(op);
				return op;
			},
		};
		return { ops, writers };
	}
	const asRecord = (result: FixResult): FeedbackRecord => ({
		schema: 'voiceflow-feedback-draft',
		version: 2,
		id: 'fb-name-2',
		device: 'dev1',
		createdAt: '2026-11-30T00:00:00Z',
		recordingId: 'rec-name',
		rawText: MISHEARD,
		feedback: FEEDBACK,
		result,
	});
	const review = () => ({ snapshot: snapshot(), active: [], history: [], revision: 'rev-1' });

	for (const [name, proposed, added] of [
		['the spelling added beside the model’s word', 'add_word', 'p0s'],
		['the word added beside the model’s spelling', 'spelling', 'p0a'],
	] as const) {
		test(`${name} saves, and its Undo takes back only it`, async () => {
			const { ops, writers } = memoryWriters();
			const record = asRecord(await find(evidence(MISHEARD, MISHEARD), answer('transcriber', [P(proposed, { from: ['Q7'], to: 'Nell', scope: 'everywhere' })])));
			expect(record.result!.fixes.map((f) => f.key)).toEqual(['p0', added]);
			const out = await applyFixes({
				record,
				selections: [{ key: added, scope: 'everywhere' }],
				evidence: evidence(MISHEARD, MISHEARD),
				review: review(),
				revisionAfter: async () => 'rev-2',
				writers,
			});
			if (!out.ok) throw new Error(out.message);
			expect(ops).toHaveLength(1);
			expect(ops[0]).toMatchObject(
				added === 'p0s'
					? { type: 'correction', from: ['Q7'], to: 'Nell', scope: { apps: ['*'] } }
					: { type: 'term', term: { text: 'Nell', heardAs: ['Q7'], apps: ['*'] } },
			);
			const entry = out.record.applied!.find((a) => a.key === added)!;
			const back = await undoFix({ record: out.record, opId: entry.opId, removeOp: writers.removeOp, revisionAfter: async () => 'rev-3' });
			if (!back.ok) throw new Error(back.message);
			expect(ops.at(-1)).toMatchObject({ type: 'tombstone', target: entry.opId });
			expect(back.record.applied!.find((a) => a.key === added)!.undoneAt).toBeTruthy();
		});
	}
});
