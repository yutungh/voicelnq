/**
 * VoiceFlow phase F: applying and undoing lasting fixes. Pure apart from the
 * writers passed in, so double-apply, stale reviews and undo are tested.
 *
 * - A fix already applied (and not undone) is never written again.
 * - If the word lists changed since the fixes were reviewed, nothing is
 *   written: the fixes are reviewed again and the person confirms again.
 * - The chosen fixes are checked together right before writing.
 * - Undo writes a tombstone for that one edit.
 *
 * VoiceFlow 0.9.16: a word fix writes a `term` edit (the whole entry); turning
 * a spelling off writes a tombstone for it, so its Undo is a tombstone for
 * that tombstone, which brings the spelling back. Spellings are turned off
 * first, so a spelling chosen to replace one is checked against the lists
 * without it.
 */
import { EVERY_APP } from '../profile/ops';
import type { WordEdit } from '../profile/op-store';
import type { ProfileSnapshot } from '../profile/types';
import { issuesOf } from './engine';
import type { DictationEvidence } from './evidence';
import type { AppliedFix, FeedbackRecord } from './log';
import { checkSelection, fixOrder, reviewProposals, type ReviewContext, type Selection, type WordChoice } from './validate';

type Saved = Promise<{ ok: true; op: { id: string; createdAt: string } } | { ok: false; message: string }>;

export type Writers = {
	saveCorrection: (c: { from: string[]; to: string; scope: { apps: string[] }; note?: string }) => Saved;
	saveAppStyle: (s: { app: string; style?: string; expression?: number }) => Saved;
	/** 0.9.16: a word, every field it keeps (it may replace a listed one). */
	saveWord: (w: WordEdit) => Saved;
	removeOp: (target: string) => Promise<{ id: string; createdAt: string }>;
};

export type ApplyOutcome =
	| { ok: true; record: FeedbackRecord }
	| { ok: false; message: string; record: FeedbackRecord; stale?: true };

/** The edit a word choice writes. */
export function wordEditOf(choice: WordChoice): WordEdit {
	const t = choice.term;
	return {
		text: t.text,
		...(t.heardAs.length ? { heardAs: t.heardAs } : {}),
		...(t.kind ? { kind: t.kind } : {}),
		...(t.gloss ? { gloss: t.gloss } : {}),
		priority: t.priority,
		apps: t.apps.length ? t.apps : [EVERY_APP],
	};
}

/** The review context for a record: its wanted text and its issues' layers. */
export function contextFor(
	record: FeedbackRecord,
	evidence: DictationEvidence,
	review: Omit<ReviewContext, 'evidence'>,
): ReviewContext {
	return {
		...review,
		evidence,
		wanted: record.wanted ?? null,
		// 0.9.24: a word named in the feedback note gets a lasting option.
		feedback: record.feedback,
		...(record.result?.contract === 2 ? { layers: issuesOf(record.result).map((i) => i.layer) } : {}),
	};
}

type Review = Omit<ReviewContext, 'evidence'> & { revision: string };

/** A revision no lists ever have: the cards must be reviewed again before an Apply. */
export const NOT_REVIEWED = 'not-reviewed';

/**
 * The record with its cards checked against these lists: fixes in force keep
 * their cards as reviewed (so their Undo stays); the others, undone ones too,
 * are reviewed again, so every preview still says what applying would do.
 */
export function refreshPending(record: FeedbackRecord, evidence: DictationEvidence, review: Review): FeedbackRecord {
	const result = record.result;
	if (!result) return record;
	const live = new Set((record.applied ?? []).filter((x) => !x.undoneAt).map((x) => x.key));
	const again = reviewProposals(result.proposals ?? [], contextFor(record, evidence, review), live);
	// 0.9.24: an option added beside a proposal (`p0a`, `p0s`) sorts after it.
	const fixes = [...result.fixes.filter((f) => live.has(f.key)), ...again.fixes].sort(
		(a, b) => fixOrder(a.key) - fixOrder(b.key),
	);
	return { ...record, result: { ...result, fixes, dropped: again.dropped, reviewedAgainst: review.revision } };
}

export async function applyFixes({
	record,
	selections: asked,
	evidence,
	review,
	revisionAfter,
	reviewAfter,
	writers,
}: {
	record: FeedbackRecord;
	selections: readonly Selection[];
	evidence: DictationEvidence;
	review: Review;
	/** The lists' revision once the edits are in (read after writing). */
	revisionAfter: () => Promise<string>;
	/**
	 * 0.9.16: the lists once the edits are in. The cards not applied are then
	 * checked again (one fix changes what another would do: two promotions
	 * compete for the same 20 words), so the next Apply uses true previews.
	 */
	reviewAfter?: () => Promise<Review | null>;
	writers: Writers;
}): Promise<ApplyOutcome> {
	const result = record.result;
	if (!result) return { ok: false, message: 'There are no fixes to apply yet.', record };
	const live = new Set((record.applied ?? []).filter((x) => !x.undoneAt).map((x) => x.key));
	const unique = asked.filter((s, i, all) => !live.has(s.key) && all.findIndex((t) => t.key === s.key) === i);
	if (unique.length === 0) return { ok: false, message: 'Tick a fix to apply first.', record };
	const ctx = contextFor(record, evidence, review);
	if (review.revision !== result.reviewedAgainst) {
		return {
			ok: false,
			stale: true,
			message:
				'Your word lists changed since these fixes were checked. Look them over again, then apply.',
			record: refreshPending(record, evidence, review),
		};
	}
	const checked = checkSelection(result.fixes, unique, ctx, live);
	if (!checked.ok) return { ok: false, message: checked.message, record };
	// Spellings are turned off before anything is written over them.
	const kindOf = (s: Selection) => result.fixes.find((f) => f.key === s.key)?.kind;
	const selections = [...unique.filter((s) => kindOf(s) === 'unspell'), ...unique.filter((s) => kindOf(s) !== 'unspell')];
	const applied: AppliedFix[] = [...(record.applied ?? [])];
	let failure: string | null = null;
	for (const sel of selections) {
		const fix = result.fixes.find((f) => f.key === sel.key);
		if (!fix) continue;
		if (fix.kind === 'unspell') {
			try {
				const tombstone = await writers.removeOp(fix.target);
				applied.push({ key: fix.key, opId: tombstone.id, appliedAt: tombstone.createdAt });
			} catch (error) {
				failure = `The spelling couldn't be turned off (${error instanceof Error ? error.message : String(error)}).`;
				break;
			}
			continue;
		}
		let saved: Awaited<Saved>;
		let scope: 'app' | 'everywhere' | undefined;
		if (fix.kind === 'spelling') {
			scope = sel.scope ?? fix.defaultScope;
			saved = await writers.saveCorrection({
				from: fix.from,
				to: fix.to,
				scope: { apps: scope === 'app' && fix.appId ? [fix.appId] : [EVERY_APP] },
				note: 'From feedback',
			});
		} else if (fix.kind === 'word') {
			scope = sel.scope ?? fix.defaultScope;
			const choice = fix.choices[scope];
			if (!choice) {
				failure = 'That word fix is no longer offered.';
				break;
			}
			saved = await writers.saveWord(wordEditOf(choice));
		} else {
			saved = await writers.saveAppStyle({
				app: fix.app,
				...(fix.style ? { style: fix.style.id } : {}),
				...(fix.expression ? { expression: fix.expression.to } : {}),
			});
		}
		if (!saved.ok) {
			failure = saved.message;
			break;
		}
		applied.push({ key: fix.key, opId: saved.op.id, ...(scope ? { scope } : {}), appliedAt: saved.op.createdAt });
	}
	const written: FeedbackRecord = { ...record, applied };
	// The lists now include these edits: the cards not applied are checked
	// against them (or, without that, the revision is just noted).
	// The edits are written: nothing below may lose the record of them.
	const after = reviewAfter ? await reviewAfter().catch(() => null) : null;
	const next = after
		? refreshPending(written, evidence, after)
		: {
				...written,
				// No fresh check: the next Apply reviews the cards again first.
				result: { ...result, reviewedAgainst: reviewAfter ? NOT_REVIEWED : await revisionAfter() },
			};
	if (failure) return { ok: false, message: failure, record: next };
	return { ok: true, record: next };
}

/**
 * A word edit is the whole entry, so a later edit of the same word (another
 * feedback, "Add a word") may carry what this one added. Undo removes this
 * edit only; when the word in force still has what it added, say so.
 */
export function stillCarried(
	record: FeedbackRecord,
	key: string,
	opId: string,
	lists: Pick<ProfileSnapshot, 'terms'> | null,
): string | null {
	const fix = record.result?.fixes.find((f) => f.key === key);
	if (!fix || fix.kind !== 'word' || !lists) return null;
	const applied = record.applied?.find((a) => a.opId === opId);
	const choice = fix.choices[applied?.scope ?? fix.defaultScope];
	if (!choice) return null;
	const now = lists.terms.find((t) => t.text.toLocaleLowerCase() === choice.term.text.toLocaleLowerCase());
	if (!now || now.id === opId) return null;
	const forms = choice.added.filter((h) => now.heardAs.some((g) => g.toLocaleLowerCase() === h.toLocaleLowerCase()));
	const raised = !!choice.priority && now.priority >= choice.priority.to && now.priority > choice.priority.from;
	if (forms.length === 0 && !raised) return null;
	return `Undone. A later change to “${choice.term.text}” still includes ${raised && forms.length === 0 ? 'its higher priority' : 'it'}; undo that change too to remove it.`;
}

export async function undoFix({
	record,
	opId,
	removeOp,
	revisionAfter,
	listsAfter,
	reviewAfter,
	isLive,
}: {
	record: FeedbackRecord;
	opId: string;
	removeOp: Writers['removeOp'];
	revisionAfter: () => Promise<string>;
	/** The word lists once the undo is in (to say when a later edit still carries a word fix). */
	listsAfter?: () => Pick<ProfileSnapshot, 'terms'> | null;
	/** 0.9.16: the lists and evidence once the undo is in, to check the other cards again. */
	reviewAfter?: () => Promise<{ evidence: DictationEvidence; review: Review } | null>;
	/**
	 * 0.9.21: whether the fix's edit is still in force. A style fix that
	 * Settings > Style for each app has since replaced is still undone (its
	 * tombstone is written, so undoing the Settings change can't bring it
	 * back), and the person is told nothing changed now.
	 */
	isLive?: (opId: string) => Promise<boolean>;
}): Promise<{ ok: true; record: FeedbackRecord; message?: string } | { ok: false; message: string }> {
	const entry = record.applied?.find((x) => x.opId === opId && !x.undoneAt);
	if (!entry) return { ok: false, message: 'That fix is not applied.' };
	const isStyle = record.result?.fixes.find((f) => f.key === entry.key)?.kind === 'style';
	const replaced = isStyle && isLive ? !(await isLive(entry.opId).catch(() => true)) : false;
	const tombstone = await removeOp(entry.opId);
	const note = replaced
		? 'This fix was already replaced in Settings; the app’s current style is unchanged.'
		: listsAfter
			? stillCarried(record, entry.key, entry.opId, listsAfter())
			: null;
	const undone: FeedbackRecord = {
		...record,
		applied: (record.applied ?? []).map((x) =>
			x.opId === entry.opId ? { ...x, undoneAt: tombstone.createdAt, tombstoneId: tombstone.id } : x,
		),
	};
	// The tombstone is written: nothing below may fail the undo.
	const after = reviewAfter && undone.result ? await reviewAfter().catch(() => null) : null;
	const next: FeedbackRecord = after
		? refreshPending(undone, after.evidence, after.review)
		: undone.result
			? {
					...undone,
					// No fresh check: the next Apply reviews the cards again first.
					result: { ...undone.result, reviewedAgainst: reviewAfter ? NOT_REVIEWED : await revisionAfter() },
				}
			: undone;
	return { ok: true, ...(note ? { message: note } : {}), record: next };
}
