/**
 * VoiceFlow phase F: every lasting fix the model proposes is checked here,
 * deterministically, against the merged word lists before the person sees
 * it, and again when they apply it (PLAN-v2: "whole-word, once,
 * non-cascading, collision examples shown").
 *
 * - A spelling must name forms that really are in this dictation (whole
 *   words), must not be a common word or one of the person's own words, and
 *   must not chain, cycle or clash with a spelling in force
 *   (`validateNewCorrection`). Corrections apply once, in one pass, so a new
 *   one never rewrites another's output.
 * - Its consequences are shown: "this would also change: …", from the
 *   person's recent dictations in the same scope.
 * - A style fix is bounded: this app's style (a word-list style or Raw; from
 *   0.9.21 also a built-in or another style on this PC) and expression (0–4,
 *   at most two steps), nothing else.
 *
 * Pure: the caller passes the snapshot, the corrections in force and the
 * recent dictations.
 */
import {
	applyCorrections,
	EVERY_APP,
	OP_SCHEMA,
	OP_VERSION,
	sameForm,
	validateNewCorrection,
	validRuleId,
	type CorrectionOp,
} from '../profile/ops';
import type { ProfileSnapshot, ProfileTerm } from '$lib/profile/types';
import { builtInTitle, isDeviceStyleRef, styleRefOf } from '../profile/style-refs';
import type { Layer, ModelProposal } from './contract';
import { availableStyles, type DeviceStyleRef } from './prompt';
import { spellingRefs, type DictationEvidence } from './evidence';
import { hasWords } from './stage-diff';
import { buildPrompt } from '../profile/prompt';
import { coversApp, effectOf, findWord, ladderStep, placeOf, withWord, type LadderStep, type WordStep } from './word-ladder';

export const EXPRESSION_NAMES = ['Reserved', 'Subtle', 'Natural', 'Lively', 'Expressive'] as const;
const DEFAULT_LEVEL = 2;
const MAX_STEP = 2;
const MAX_EXAMPLES = 3;

/** Words a spelling may never rewrite: too common to be a mishearing. */
const COMMON = new Set(
	(
		'a an the and or but if of to in on at by for from with as is are was were be been am i me my you your ' +
		'he she it we they them our us his her its this that these those there here what which who when where why ' +
		'how not no yes do does did done have has had will would can could should shall may might must just so ' +
		'than then too very up down out over all any some one two get got go going ok okay hi hey thanks please ' +
		"i'm i'll i've i'd you're you'll you've we're we'll we've they're they'll it's that's there's what's " +
		"let's don't doesn't didn't can't won't isn't aren't wasn't weren't haven't hasn't wouldn't couldn't shouldn't"
	).split(' '),
);

export type Example = { recordingId: string; before: string; after: string };

export type ScopeCheck =
	| { ok: true; alsoChanges: Example[]; alsoCount: number }
	| { ok: false; message: string };

export type SpellingFix = {
	kind: 'spelling';
	key: string;
	/** v2: the issue it fixes (v1 answers: 0). */
	issue?: number;
	/**
	 * v2: it replaces a spelling this review also offers to turn off: it can
	 * only be applied with that one (its keys).
	 */
	requires?: string[];
	from: string[];
	to: string;
	reason: string;
	/** The app's id for the "in <app> only" scope (null: unknown app). */
	appId: string | null;
	appName: string | null;
	defaultScope: 'app' | 'everywhere';
	/** One check per scope the person can choose. */
	checks: { app: ScopeCheck | null; everywhere: ScopeCheck };
};

export type StyleFix = {
	kind: 'style';
	key: string;
	issue?: number;
	reason: string;
	app: string;
	appName: string | null;
	/** The style to use for this app: a word-list style id or `raw`. */
	style: { id: string; name: string } | null;
	expression: { from: number; to: number } | null;
	/** The app rule this replaces, in plain words, when there is one. */
	replaces: string | null;
	label: string;
};

export type WordChoice = Extract<LadderStep, { ok: true }>;

/** v2: a word fix up the ladder (a heard-as form, a new word, a raised priority). */
export type WordFix = {
	kind: 'word';
	key: string;
	issue: number;
	reason: string;
	/** The step every choice takes (the same step in each scope). */
	step: WordStep;
	/** When the model asked for another step: why this one instead. */
	adjusted: string | null;
	word: string;
	appId: string | null;
	appName: string | null;
	/** A new word's scope is chosen; a listed word keeps its own (one choice). */
	defaultScope: 'app' | 'everywhere';
	choices: Partial<Record<'app' | 'everywhere', WordChoice>>;
};

/** v2: turn off a saved spelling that changed this dictation (an edit's tombstone). */
export type UnspellFix = {
	kind: 'unspell';
	key: string;
	issue: number;
	reason: string;
	/** The spelling's id (the edit the tombstone removes). */
	target: string;
	heard: string;
	written: string;
	label: string;
};

export type ReviewedFix = SpellingFix | StyleFix | WordFix | UnspellFix;

export type Dropped = { reason: string; issue?: number };

export type HistoryText = { recordingId: string; appId: string | null; text: string };

export type ReviewContext = {
	evidence: DictationEvidence;
	/** Word lists in force (null: off, this device's edits only). */
	snapshot: ProfileSnapshot | null;
	/** Spellings in force: every layer's with word lists on, else this device's. */
	active: readonly CorrectionOp[];
	/** App rules from this device's edits (word lists off). */
	localAppRules?: ReadonlyMap<string, { style?: string; expression?: number }>;
	/**
	 * 0.9.21: this PC's styles (the built-ins included), which an app's
	 * style fix may also name (`styles_available`).
	 */
	deviceStyles?: readonly DeviceStyleRef[];
	/** Recent dictations, newest first (the subject is skipped). */
	history: readonly HistoryText[];
	/** v2: what the person said it should have said (their words, the truth). */
	wanted?: string | null;
	/**
	 * 0.9.24: the person's feedback note. A word they name in it ("it's
	 * Nell, her name") always gets a lasting option: adding it to their words.
	 */
	feedback?: string | null;
	/** v2: the layer of each issue in the answer, by index. */
	layers?: readonly Layer[];
};

function pseudo(from: string[], to: string, apps: string[], id = 'candidate'): CorrectionOp {
	return {
		schema: OP_SCHEMA,
		version: OP_VERSION,
		id,
		device: 'candidate',
		createdAt: '',
		type: 'correction',
		from,
		to,
		scope: { apps },
	};
}

function snippetAround(text: string, heard: string): string {
	const at = text.toLocaleLowerCase().indexOf(heard.toLocaleLowerCase());
	if (at < 0) return text.slice(0, 80);
	const start = Math.max(0, at - 30);
	const end = Math.min(text.length, at + heard.length + 30);
	return `${start > 0 ? '…' : ''}${text.slice(start, end).replace(/\s+/g, ' ').trim()}${end < text.length ? '…' : ''}`;
}

/** What else a spelling would change, in the dictations it would cover. */
export function collisions(
	candidate: CorrectionOp,
	history: readonly HistoryText[],
	subjectId: string,
): { alsoChanges: Example[]; alsoCount: number } {
	const alsoChanges: Example[] = [];
	let alsoCount = 0;
	const everywhere = candidate.scope.apps.includes(EVERY_APP);
	for (const h of history) {
		if (h.recordingId === subjectId || !h.text) continue;
		if (!everywhere && (!h.appId || !candidate.scope.apps.includes(h.appId))) continue;
		const { changes } = applyCorrections(h.text, [candidate], h.appId);
		if (changes.length === 0) continue;
		alsoCount += 1;
		if (alsoChanges.length < MAX_EXAMPLES) {
			const heard = changes[0]?.heard ?? '';
			const before = snippetAround(h.text, heard);
			alsoChanges.push({
				recordingId: h.recordingId,
				before,
				after: applyCorrections(before, [candidate], h.appId).text,
			});
		}
	}
	return { alsoChanges, alsoCount };
}

/** A spelling scope the word lists accept (see the Rust `check_apps`). */
export function validScopeApp(app: string | null | undefined): app is string {
	return !!app && app.length <= 200 && app === app.toLowerCase() && !/[\r\n<>]/.test(app) && app !== EVERY_APP;
}

/**
 * The app id an app rule (style, expression) is keyed by: the macOS bundle
 * id when there is one (the word lists' convention there), else the exe name.
 */
export function ruleAppOf(evidence: DictationEvidence): string | null {
	for (const id of [evidence.appBundleId, evidence.appId]) {
		const lower = id?.toLowerCase();
		if (lower && validRuleId(lower)) return lower;
	}
	return null;
}

const LETTER = /[\p{L}\p{N}]/u;

/** Forms of `from` found as whole words in the dictation's own texts. */
function groundedForms(from: string[], evidence: DictationEvidence): string[] {
	const texts = [evidence.rawText, evidence.tidyOutput, evidence.deliveredText].filter(
		(t): t is string => !!t,
	);
	return from.filter((f) =>
		texts.some((t) => applyCorrections(t, [pseudo([f], `\u0000${f}`, [EVERY_APP])]).changes.length > 0),
	);
}

/** A spelling's problems that don't depend on its scope; null when none. */
function spellingProblem(
	from: string[],
	to: string,
	snapshot: ProfileSnapshot | null,
): string | null {
	for (const f of from) {
		// A heard form is a word or words: it starts and ends with a letter or digit.
		if (!LETTER.test(f.at(0) ?? '') || !LETTER.test(f.at(-1) ?? ''))
			return `“${f}” isn’t a word VoiceLnq can correct.`;
		const words = f.toLocaleLowerCase().split(/[^\p{L}\p{N}'’]+/u).filter(Boolean);
		const common = (w: string) => {
			const plain = w.replace(/’/g, "'");
			return COMMON.has(plain) || COMMON.has(plain.replace(/'s$/, ''));
		};
		if (f.length < 2 || words.every(common))
			return `“${f}” is too common a word to change everywhere it appears.`;
		const own = snapshot?.terms.find((t) => sameForm(t.text, f));
		if (own) return `“${own.text}” is one of your words, so it isn’t changed.`;
	}
	return null;
}

/**
 * Checks one spelling in one scope against the spellings in force and the
 * other fixes chosen with it (so two fixes can't form a chain together).
 */
export function checkSpelling(
	fix: Pick<SpellingFix, 'from' | 'to'>,
	apps: string[],
	ctx: Pick<ReviewContext, 'active' | 'history' | 'snapshot'> & { subjectId: string },
	alsoChosen: readonly CorrectionOp[] = [],
): ScopeCheck {
	const problem = spellingProblem(fix.from, fix.to, ctx.snapshot);
	if (problem) return { ok: false, message: problem };
	const checked = validateNewCorrection([...ctx.active, ...alsoChosen], {
		from: fix.from,
		to: fix.to,
		scope: { apps },
	});
	if (!checked.ok) return checked;
	return { ok: true, ...collisions(pseudo(fix.from, fix.to, apps), ctx.history, ctx.subjectId) };
}

function appRule(
	snapshot: ProfileSnapshot | null,
	local: ReviewContext['localAppRules'],
	app: string,
): { style?: string; expression?: number } | null {
	if (snapshot) {
		for (const rule of snapshot.apps) {
			if (!rule || typeof rule !== 'object') continue;
			const r = rule as { id?: unknown; style?: unknown; expression?: unknown };
			if (typeof r.id !== 'string' || r.id.toLowerCase() !== app) continue;
			return {
				...(typeof r.style === 'string' ? { style: r.style } : {}),
				...(typeof r.expression === 'number' ? { expression: r.expression } : {}),
			};
		}
		return null;
	}
	return local?.get(app) ?? null;
}

/**
 * A style's name by the reference a rule stores: the word lists' label, or
 * (0.9.21) this PC's style's name, a built-in's as it ships, or the id.
 */
function styleName(
	snapshot: ProfileSnapshot | null,
	id: string,
	deviceStyles: readonly DeviceStyleRef[] = [],
): string {
	if (id === 'raw') return 'Raw';
	return (
		snapshot?.styles.find((s) => s.id === id)?.label ||
		availableStyles(snapshot, deviceStyles).find((s) => s.id === id)?.name ||
		builtInTitle(id) ||
		id
	);
}

/** Whether a fix may switch an app to this style: one offered to the model (`availableStyles`). */
function styleOffered(ctx: Pick<ReviewContext, 'snapshot' | 'deviceStyles'>, id: string): boolean {
	return availableStyles(ctx.snapshot, ctx.deviceStyles ?? []).some((s) => s.id === id);
}

function reviewStyle(
	p: Extract<ModelProposal, { type: 'style_adjust' }>,
	ctx: ReviewContext,
	key: string,
): StyleFix | Dropped {
	const { evidence, snapshot } = ctx;
	const app = ruleAppOf(evidence) ?? '';
	if (!app)
		return { reason: 'A style change needs to know the app, and this dictation’s app isn’t known.' };
	// 0.9.21: a built-in or PC style is current too, by its reference.
	const current = styleRefOf(evidence.styleId);
	let style: StyleFix['style'] = null;
	if (p.styleId) {
		// 0.9.21: a word-list style, a built-in or another style on this PC,
		// or Raw; with word lists off too (the edit is kept on this PC).
		if (!styleOffered(ctx, p.styleId))
			return { reason: 'A suggested style isn’t one of yours, so it was left out.' };
		if (p.styleId !== current)
			style = { id: p.styleId, name: styleName(snapshot, p.styleId, ctx.deviceStyles) };
	}
	let expression: StyleFix['expression'] = null;
	const target = style?.id ?? current;
	if (p.expressionDelta !== null && target !== 'raw') {
		const own =
			current && current !== 'raw'
				? snapshot?.styles.find((s) => s.id === current)?.expression
				: undefined;
		const base =
			typeof evidence.expression === 'number'
				? evidence.expression
				: typeof own === 'number'
					? own
					: DEFAULT_LEVEL;
		const step = Math.max(-MAX_STEP, Math.min(MAX_STEP, p.expressionDelta));
		const to = Math.max(0, Math.min(4, base + step));
		if (to !== base) expression = { from: base, to };
	}
	if (!style && !expression) return { reason: 'A style suggestion would change nothing, so it was left out.' };
	const appName = evidence.appName ?? app;
	const parts: string[] = [];
	if (style) parts.push(style.id === 'raw' ? 'skip tidy-up (Raw)' : `use the ${style.name} style`);
	if (expression)
		parts.push(
			`make tidy-up ${expression.to < expression.from ? 'more reserved' : 'more expressive'} (${EXPRESSION_NAMES[expression.from]} → ${EXPRESSION_NAMES[expression.to]})`,
		);
	const rule = appRule(snapshot, ctx.localAppRules, app);
	const replaces =
		rule && (rule.style !== undefined || rule.expression !== undefined)
			? `Replaces the current rule for ${appName}${rule.style ? ` (${styleName(snapshot, rule.style, ctx.deviceStyles)} style)` : ''}.`
			: null;
	return {
		kind: 'style',
		key,
		reason: p.reason,
		app,
		appName: evidence.appName ?? null,
		style,
		expression,
		replaces,
		label: `In ${appName}, ${parts.join(' and ')}`,
	};
}

const isCommon = (form: string) => {
	const words = form.toLocaleLowerCase().split(/[^\p{L}\p{N}'’]+/u).filter(Boolean);
	const common = (w: string) => {
		const plain = w.replace(/’/g, "'");
		return COMMON.has(plain) || COMMON.has(plain.replace(/'s$/, ''));
	};
	return form.length < 2 || words.every(common);
};

const q = (s: string) => `“${s}”`;

const LAYER_NAMES: Record<string, string> = {
	household: 'household list',
	generated: 'list made from your notes',
	personal: 'personal list',
	default: 'built-in list',
};

/** The spelling's layer: from the merged lists, or this device's edits when they are off. */
function layerOfSpelling(ctx: ReviewContext, id: string): string | null {
	if (!ctx.snapshot) return ctx.active.some((c) => c.id === id) ? 'edit' : null;
	return ctx.snapshot.corrections.find((c) => c.id === id)?.layer ?? null;
}

function reviewUnspell(
	p: Extract<ModelProposal, { type: 'disable_spelling' }>,
	ctx: ReviewContext,
	key: string,
	issue: number,
): UnspellFix | Dropped {
	const applied = spellingRefs(ctx.evidence).find((s) => s.ref === p.spellingRef);
	if (!applied) return { reason: 'A suggestion named a spelling that didn’t change this dictation, so it was left out.', issue };
	const label = `${q(applied.heard)} → ${q(applied.written)}`;
	if (!ctx.active.some((c) => c.id === applied.id))
		return { reason: `The spelling ${label} is already off.`, issue };
	const layer = layerOfSpelling(ctx, applied.id);
	if (layer !== 'edit')
		return {
			reason: `The spelling ${label} comes from your ${LAYER_NAMES[layer ?? ''] ?? 'word lists'}, so it is changed there, not here.`,
			issue,
		};
	return {
		kind: 'unspell',
		key,
		issue,
		reason: p.reason,
		target: applied.id,
		heard: applied.heard,
		written: applied.written,
		label: `Turn off the spelling ${label}`,
	};
}

const STEP_WORDS: Record<WordStep, string> = {
	heard_as: 'a heard-as form',
	add_word: 'a new word',
	raise_priority: 'a higher priority',
};

function reviewWord(
	p: Extract<ModelProposal, { type: 'heard_as' | 'add_word' | 'raise_priority' }>,
	from: string[],
	ctx: ReviewContext,
	key: string,
	issue: number,
	appId: string | null,
	/**
	 * 0.9.24: the word may be added with no heard form: the person named it,
	 * or speech-to-text wrote it right (the tidy-up changed it).
	 */
	bare = false,
): WordFix | Dropped {
	const snapshot = ctx.snapshot;
	if (!snapshot) return { reason: `A word fix for ${q(p.to)} needs word lists, so it was left out.`, issue };
	const to = p.to.trim().replace(/\s+/g, ' ');
	if (isCommon(to)) return { reason: `${q(to)} is too common a word to add.`, issue };
	// A word a saved spelling rewrites would never reach the text as written.
	const rewritten = ctx.active.find((c) => c.from.some((f) => sameForm(f, to)) && c.to !== to);
	if (rewritten)
		return { reason: `A saved spelling changes ${q(to)} to ${q(rewritten.to)}, so the word can’t be listed as it is.`, issue };
	const other = from.filter((f) => !sameForm(f, to));
	const heard = other.filter((f) => !isCommon(f));
	if (heard.length === 0 && bare && p.type !== 'raise_priority') {
		// Adding the word is the fix; one already listed for this app has nothing
		// to add (one listed for other apps starts applying in this one).
		const listed = findWord(snapshot, to);
		if (listed && (coversApp(listed, appId) || !appId))
			return { reason: `${q(listed.text)} is already in your words, so there’s nothing to add.`, issue };
		if (listed && appId) {
			// The listed entry, now in this app too: nothing else changes (no priority raised).
			const term: ProfileTerm = { ...listed, heardAs: [...listed.heardAs], apps: [...listed.apps, appId] };
			const choice: WordChoice = { ok: true, step: 'add_word', term, replaces: listed, added: [], priority: null, widened: true, effect: effectOf(snapshot, appId, term) };
			return {
				kind: 'word',
				key,
				issue,
				reason: p.reason,
				step: 'add_word',
				adjusted: `${q(listed.text)} is in your words for other apps, so this adds it for ${ctx.evidence.appName ?? 'this app'} too.`,
				word: listed.text,
				appId,
				appName: ctx.evidence.appName ?? null,
				defaultScope: 'app',
				choices: { app: choice },
			};
		}
		p = { type: 'add_word', from: [], to, scope: p.type === 'add_word' ? p.scope : 'app', reason: p.reason };
	} else if (heard.length === 0 && p.type !== 'raise_priority')
		return {
			reason: `A word fix for ${q(to)} was left out: ${
				other.length === 0 ? 'speech-to-text already wrote it that way' : 'the heard form is too common a word'
			}.`,
			issue,
		};
	const scopes: Array<'app' | 'everywhere'> = p.type === 'add_word' ? (appId ? ['app', 'everywhere'] : ['everywhere']) : ['app'];
	const choices: WordFix['choices'] = {};
	let first: Extract<LadderStep, { ok: false }> | null = null;
	for (const scope of scopes) {
		const step = ladderStep(snapshot, p.type, { word: to, heard, appId, scope });
		if (step.ok) choices[scope] = step;
		else first ??= step;
	}
	const picked = Object.values(choices)[0];
	if (!picked) return { reason: `A word fix for ${q(to)} was left out: ${first?.message ?? 'it can’t be saved.'}`, issue };
	// A listed word keeps its own scope: one choice, shown as it is.
	const listed = !!picked.replaces;
	if (listed) {
		for (const k of Object.keys(choices) as Array<'app' | 'everywhere'>) if (choices[k] !== picked) delete choices[k];
	}
	const defaultScope: 'app' | 'everywhere' = listed
		? picked.term.apps.includes(EVERY_APP)
			? 'everywhere'
			: 'app'
		: p.type === 'add_word' && p.scope === 'everywhere'
			? 'everywhere'
			: choices.app
				? 'app'
				: 'everywhere';
	if (listed && !choices[defaultScope]) {
		choices[defaultScope] = picked;
		delete choices[defaultScope === 'app' ? 'everywhere' : 'app'];
	}
	const adjusted =
		picked.step === p.type
			? null
			: picked.step === 'add_word'
				? `${q(to)} isn’t in your words yet, so this adds it.`
				: p.type === 'add_word'
					? `${q(to)} is already in your words, so this gives it ${STEP_WORDS[picked.step]} instead.`
					: `${q(to)} already has that heard form, so this gives it ${STEP_WORDS[picked.step]} instead.`;
	return {
		kind: 'word',
		key,
		issue,
		reason: p.reason,
		step: picked.step,
		adjusted,
		word: picked.term.text,
		appId,
		appName: ctx.evidence.appName ?? null,
		defaultScope,
		choices,
	};
}

/**
 * Reviews the model's proposals. Each comes back ready to show (unchecked),
 * or is dropped with a plain reason.
 *
 * v2: each proposal belongs to an issue whose layer the model chose, and
 * the stage evidence must support it: a hearing fix names a form that is in
 * what speech-to-text heard; a word the person said it should be must be in
 * what they typed; a spelling turned off must have changed this dictation
 * and be an edit (one inside a word-list file is changed there).
 */
export function reviewProposals(
	proposals: readonly ModelProposal[],
	ctx: ReviewContext,
	/** Keys already applied (and kept as they were reviewed): not reviewed again. */
	skip: ReadonlySet<string> = new Set(),
): { fixes: ReviewedFix[]; dropped: Dropped[] } {
	const fixes: ReviewedFix[] = [];
	const dropped: Dropped[] = [];
	const appId = validScopeApp(ctx.evidence.appId) ? ctx.evidence.appId : null;
	const subjectId = ctx.evidence.recordingId;
	const wanted = ctx.wanted?.trim() ? ctx.wanted : null;
	const raw = ctx.evidence.rawText ?? '';
	const layerOf = (p: ModelProposal): Layer | null => (p.issue !== undefined ? (ctx.layers?.[p.issue] ?? null) : null);
	const notWanted = (to: string, issue: number) =>
		wanted && !hasWords(wanted, to)
			? { reason: `A fix writing ${q(to)} was left out: that isn’t in what you said it should have said.`, issue }
			: null;

	// Spellings turned off come first: a new spelling may replace one of them.
	const unspells = new Map<string, UnspellFix>();
	proposals.forEach((p, i) => {
		if (p.type !== 'disable_spelling' || skip.has(`p${i}`)) return;
		const issue = p.issue ?? 0;
		const reviewed = reviewUnspell(p, ctx, `p${i}`, issue);
		if ('kind' in reviewed) {
			if ([...unspells.values()].some((u) => u.target === reviewed.target))
				dropped.push({ reason: 'Two suggestions turned off the same spelling, so only the first is offered.', issue });
			else unspells.set(reviewed.key, reviewed);
		} else dropped.push(reviewed);
	});
	const offTargets = new Set([...unspells.values()].map((u) => u.target));
	const activeWithout = ctx.active.filter((c) => !offTargets.has(c.id));

	/** A spelling, checked; null when it was offered, else why not. */
	const offerSpelling = (from: string[], to: string, reason: string, key: string, issue: number): Dropped | null => {
		if (fixes.some((f) => f.kind === 'spelling' && f.from.some((g) => from.some((h) => sameForm(g, h)))))
			return { reason: 'Two suggestions changed the same word, so only the first is offered.', issue };
		const appOk = !!appId;
		const checkCtx = { active: ctx.active, history: ctx.history, snapshot: ctx.snapshot, subjectId };
		let appCheck = appOk ? checkSpelling({ from, to }, [appId], checkCtx) : null;
		let everywhere = checkSpelling({ from, to }, [EVERY_APP], checkCtx);
		let requires: string[] | undefined;
		// It may replace a spelling this review turns off: then it needs that one ticked too.
		if (!(appCheck?.ok || everywhere.ok) && offTargets.size > 0) {
			const without = { ...checkCtx, active: activeWithout };
			const a2 = appOk ? checkSpelling({ from, to }, [appId], without) : null;
			const e2 = checkSpelling({ from, to }, [EVERY_APP], without);
			if (a2?.ok || e2.ok) {
				appCheck = a2;
				everywhere = e2;
				const clashes = (u: UnspellFix) => {
					const c = ctx.active.find((x) => x.id === u.target);
					return (
						!!c &&
						(c.from.some((g) => sameForm(g, to) || from.some((h) => sameForm(g, h))) ||
							from.some((h) => sameForm(h, c.to)))
					);
				};
				const all = [...unspells.values()];
				requires = (all.some(clashes) ? all.filter(clashes) : all).map((u) => u.key);
			}
		}
		if (!(appCheck?.ok || everywhere.ok))
			return {
				reason: `A spelling for “${from[0]}” was left out: ${
					(appCheck && !appCheck.ok ? appCheck.message : !everywhere.ok ? everywhere.message : '') ||
					'it can’t be saved.'
				}`,
				issue,
			};
		fixes.push({
			kind: 'spelling',
			key,
			issue,
			...(requires ? { requires } : {}),
			from,
			to,
			reason,
			appId: appOk ? appId : null,
			appName: ctx.evidence.appName ?? null,
			// Personal and app-scoped by default; "every app" only when it is
			// the only scope that works or the person picks it.
			defaultScope: appCheck?.ok ? 'app' : 'everywhere',
			checks: { app: appCheck, everywhere },
		});
		return null;
	};

	const words = new Set<string>();
	const wordKey = (w: string) => w.trim().replace(/\s+/g, ' ').toLocaleLowerCase();
	/** A word fix, checked; null when it was offered, else why not. */
	const offerWord = (
		p: Extract<ModelProposal, { type: 'heard_as' | 'add_word' | 'raise_priority' }>,
		from: string[],
		key: string,
		issue: number,
		bare = false,
	): Dropped | null => {
		const k = wordKey(p.to);
		if (words.has(k)) return { reason: `Two suggestions changed ${q(p.to)}, so only the first is offered.`, issue };
		const reviewed = reviewWord(p, from, ctx, key, issue, appId, bare);
		if (!('kind' in reviewed)) return reviewed;
		words.add(k);
		fixes.push(reviewed);
		return null;
	};

	// 0.9.24: a word the person named in their feedback (or in what it should
	// have said) always gets a lasting option.
	const named = (w: string) => !isCommon(w) && (hasWords(ctx.feedback, w) || hasWords(wanted, w));
	/** "There's no spelling to fix", naming the tidy-up only when the texts show it wrote the word. */
	const noSpelling = (form: string, to: string, adding: boolean) => {
		const tidy = ctx.evidence.tidyOutput;
		const tidyMade = !!ctx.evidence.rawText?.trim() && typeof tidy === 'string' && hasWords(tidy, form) && !hasWords(raw, form);
		return `No spelling to save for ${q(form)}: ${
			tidyMade ? 'the tidy-up wrote that word, not speech-to-text' : 'speech-to-text didn’t write it'
		}.${adding ? ` Adding ${q(to)} to your words helps ${tidyMade ? 'the tidy-up keep it' : 'it come out right'}.` : ''}`;
	};
	/** Proposals whose named word may get the other option too (after all of the model's own are reviewed). */
	const later: { p: Extract<ModelProposal, { type: 'spelling' | 'add_word' | 'heard_as' }>; key: string; from: string[]; issue: number }[] = [];
	/** Forms of spellings already saved from this review. */
	const savedForms: string[] = [];
	/** Whether a saved spelling of this form would fire on this text (the runtime matcher). */
	const fires = (text: string, form: string) =>
		applyCorrections(text, [pseudo([form], `\u0000${form}`, [EVERY_APP])]).changes.length > 0;

	proposals.forEach((p, i) => {
		const key = `p${i}`;
		const issue = p.issue ?? 0;
		const layer = layerOf(p);
		if (p.type === 'disable_spelling') {
			const u = skip.has(key) ? undefined : unspells.get(key);
			if (u) fixes.push(u);
			return;
		}
		if (p.type === 'style_adjust') {
			if (skip.has(key)) return;
			const reviewed = reviewStyle(p, ctx, key);
			if ('kind' in reviewed) {
				if (fixes.some((f) => f.kind === 'style'))
					dropped.push({ reason: 'Only one style change is offered at a time.', issue });
				else fixes.push({ ...reviewed, issue });
			} else dropped.push({ ...reviewed, issue });
			return;
		}
		// A hearing problem names what speech-to-text wrote; so does a word
		// added because the tidy-up changed it (its heard forms).
		const staged = layer === 'transcriber' || layer === 'style-prompt';
		let from = staged ? p.from.filter((f) => hasWords(raw, f)) : groundedForms(p.from, ctx.evidence);
		// A spelling must also be one the saved spelling would really fire on.
		if (staged && p.type === 'spelling') from = from.filter((f) => fires(raw, f));
		// 0.9.24: a word may be added with no heard form when the person named
		// it or speech-to-text wrote it as it should be.
		const bare = staged && (named(p.to) || hasWords(raw, p.to));
		if (from.length === 0 && !bare) {
			dropped.push({
				reason:
					p.from.length === 0
						? `A word fix for ${q(p.to)} was left out: it isn’t in your feedback or in what speech-to-text wrote.`
						: staged
							? noSpelling(p.from[0] ?? '', p.to, false)
							: `A spelling for ${q(p.from[0] ?? '')} was left out: that word isn’t in this dictation.`,
				issue,
			});
			return;
		}
		const unwanted = notWanted(p.to, issue);
		if (unwanted) {
			dropped.push(unwanted);
			return;
		}
		// A saved-spelling problem re-spells only what a saved spelling changed here.
		if (layer === 'spelling' && p.type === 'spelling') {
			const applied = spellingRefs(ctx.evidence);
			if (!from.every((f) => applied.some((s) => sameForm(s.heard, f)))) {
				dropped.push({
					reason: `A spelling for ${q(from[0] ?? '')} was left out: no saved spelling changed that word in this dictation.`,
					issue,
				});
				return;
			}
		}
		if (from.length === 0) {
			// Nothing speech-to-text wrote to correct: adding the word is the fix.
			if (skip.has(key)) return;
			const added = offerWord(
				{ type: 'add_word', from: [], to: p.to, scope: p.type === 'add_word' || p.type === 'spelling' ? p.scope : 'app', reason: p.reason },
				[],
				key,
				issue,
				true,
			);
			if (p.from.length > 0) dropped.push({ reason: noSpelling(p.from[0] ?? '', p.to, !added), issue });
			if (added) dropped.push(added);
			return;
		}
		if (!skip.has(key)) {
			const out = p.type === 'spelling' ? offerSpelling(from, p.to, p.reason, key, issue) : offerWord(p, from, key, issue, bare);
			if (out) dropped.push(out);
		} else if (p.type === 'spelling') savedForms.push(...from);
		else words.add(wordKey(p.to));
		if (layer === 'transcriber' && named(p.to) && p.type !== 'raise_priority') later.push({ p, key, from, issue });
	});

	// 0.9.24: a misheard word the person named gets both lasting options: the
	// spelling of what speech-to-text wrote, and the word in their words. One
	// is added only when the review doesn't already offer (or hasn't saved) it.
	let companions = 0;
	const spelled = (h: string) =>
		savedForms.some((m) => sameForm(m, h)) || fixes.some((f) => f.kind === 'spelling' && f.from.some((g) => sameForm(g, h)));
	for (const { p, key, from, issue } of later) {
		if (companions >= MAX_COMPANIONS) break;
		if (p.type === 'spelling') {
			const k = `${key}a`;
			if (words.has(wordKey(p.to))) continue;
			if (skip.has(k)) {
				companions += 1;
				words.add(wordKey(p.to));
				continue;
			}
			const out = offerWord(
				{ type: 'add_word', from, to: p.to, scope: p.scope, reason: `Adds ${q(p.to)} to your words too, so it comes out right in other sentences.` },
				from,
				k,
				issue,
				true,
			);
			if (!out) companions += 1;
		} else {
			const k = `${key}s`;
			const heard = from.filter((f) => !sameForm(f, p.to) && !isCommon(f) && fires(raw, f));
			if (heard.length === 0 || heard.some(spelled)) continue;
			if (skip.has(k)) {
				companions += 1;
				continue;
			}
			const out = offerSpelling(heard, p.to, `Also always writes ${q(p.to)} when speech-to-text writes ${heard.map(q).join(' or ')}.`, k, issue);
			if (!out) companions += 1;
		}
	}
	fixes.sort((a, b) => fixOrder(a.key) - fixOrder(b.key));
	return { fixes, dropped };
}

/** Options added for a word the person named (0.9.24), at most, per review. */
export const MAX_COMPANIONS = 2;

/**
 * A fix's place in the result: its proposal's order, then (0.9.24) the
 * option added beside it (`p3a`: the word added, `p3s`: the spelling).
 */
export function fixOrder(key: string): number {
	const m = /^p(\d+)([as]?)$/.exec(key);
	if (!m) return Number.MAX_SAFE_INTEGER;
	return Number(m[1]) * 3 + (m[2] === 'a' ? 1 : m[2] === 's' ? 2 : 0);
}

export type Selection = { key: string; scope?: 'app' | 'everywhere' };

/**
 * Checks the chosen fixes together, in order, right before they are written:
 * each spelling against the ones in force (less any chosen to be turned off)
 * plus the ones chosen before it.
 */
export function checkSelection(
	fixes: readonly ReviewedFix[],
	selection: readonly Selection[],
	ctx: ReviewContext,
	/** Keys already applied and not undone (a required "turn off" may be one). */
	applied: ReadonlySet<string> = new Set(),
): { ok: true } | { ok: false; key: string; message: string } {
	const chosen: CorrectionOp[] = [];
	const picked = new Set(selection.map((s) => s.key));
	const off = new Set(
		fixes.filter((f): f is UnspellFix => f.kind === 'unspell' && picked.has(f.key)).map((f) => f.target),
	);
	const checkCtx = {
		active: ctx.active.filter((c) => !off.has(c.id)),
		history: ctx.history,
		snapshot: ctx.snapshot,
		subjectId: ctx.evidence.recordingId,
	};
	let styles = 0;
	const words = new Set<string>();
	for (const sel of selection) {
		const fix = fixes.find((f) => f.key === sel.key);
		if (!fix) return { ok: false, key: sel.key, message: 'That fix is no longer offered.' };
		if (fix.kind === 'style') {
			styles += 1;
			if (styles > 1) return { ok: false, key: sel.key, message: 'Choose one style change at a time.' };
			// 0.9.21: a built-in or PC style must still be on this PC.
			if (
				fix.style &&
				fix.style.id !== 'raw' &&
				!ctx.snapshot?.styles.some((s) => s.id === fix.style?.id) &&
				!styleOffered(ctx, fix.style.id)
			)
				return {
					ok: false,
					key: sel.key,
					message: isDeviceStyleRef(fix.style.id)
						? `The ${fix.style.name} style is no longer on this PC.`
						: `The ${fix.style.name} style is no longer in your word lists.`,
				};
			continue;
		}
		if (fix.kind === 'unspell') {
			if (!ctx.active.some((c) => c.id === fix.target))
				return { ok: false, key: sel.key, message: `The spelling “${fix.heard}” → “${fix.written}” is already off.` };
			continue;
		}
		if (fix.kind === 'word') {
			const scope = sel.scope ?? fix.defaultScope;
			if (!fix.choices[scope])
				return { ok: false, key: sel.key, message: `${q(fix.word)} can’t be saved ${scope === 'app' ? 'for this app only' : 'for every app'}.` };
			const k = fix.word.toLocaleLowerCase();
			if (words.has(k)) return { ok: false, key: sel.key, message: `Choose one change to ${q(fix.word)} at a time.` };
			words.add(k);
			continue;
		}
		if (fix.requires?.length && !fix.requires.some((r) => picked.has(r) || applied.has(r)))
			return {
				ok: false,
				key: sel.key,
				message: `This spelling replaces one that is on now: tick “Turn off” for that one too.`,
			};
		const scope = sel.scope ?? fix.defaultScope;
		if (scope === 'app' && !fix.appId)
			return { ok: false, key: sel.key, message: 'This app isn’t known, so the spelling can only apply in every app.' };
		const apps = scope === 'app' && fix.appId ? [fix.appId] : [EVERY_APP];
		const check = checkSpelling(fix, apps, checkCtx, chosen);
		if (!check.ok) return { ok: false, key: sel.key, message: check.message };
		chosen.push(pseudo(fix.from, fix.to, apps, `chosen-${chosen.length}`));
	}
	// Word fixes share the transcriber's 20: each was previewed alone, so
	// together they must still do what their cards said.
	const wordPicks = selection.flatMap((sel) => {
		const fix = fixes.find((f): f is WordFix => f.key === sel.key && f.kind === 'word');
		const choice = fix?.choices[sel.scope ?? fix.defaultScope];
		return fix && choice ? [{ fix, choice }] : [];
	});
	// 0.9.24: a word added with a spelling chosen beside it that rewrites it
	// would never reach the text as written.
	for (const { fix, choice } of wordPicks) {
		const rewrites = chosen.find((c) => c.from.some((f) => sameForm(f, choice.term.text)) && c.to !== choice.term.text);
		if (rewrites)
			return {
				ok: false,
				key: fix.key,
				message: `A spelling you chose changes ${q(fix.word)} to ${q(rewrites.to)}, so the word can’t be added as it is. Choose one of them.`,
			};
	}
	if (wordPicks.length > 1 && ctx.snapshot) {
		let lists: Pick<ProfileSnapshot, 'terms' | 'defaults'> = ctx.snapshot;
		for (const { choice } of wordPicks) lists = withWord(lists, choice.term);
		const compete = (key: string, word: string) => ({
			ok: false as const,
			key,
			message: `Together these word fixes don’t do what each card says (they compete for the transcriber’s 20 words). Apply ${q(word)} on its own, then look at the others again.`,
		});
		for (const { fix, choice } of wordPicks) {
			const place = placeOf(lists, fix.appId, choice.term.text);
			if (place.transcriber !== choice.effect.after.transcriber || place.tidy !== choice.effect.after.tidy)
				return compete(fix.key, fix.word);
		}
		// And the words they push out together are the ones the cards named.
		const own = new Set(wordPicks.map(({ choice }) => choice.term.text.toLocaleLowerCase()));
		const byApp = new Map<string | null, typeof wordPicks>();
		for (const pick of wordPicks) byApp.set(pick.fix.appId, [...(byApp.get(pick.fix.appId) ?? []), pick]);
		for (const [appId, picks] of byApp) {
			const before = buildPrompt(ctx.snapshot, appId).sent;
			const after = new Set(buildPrompt(lists, appId).sent.map((w) => w.toLocaleLowerCase()));
			const out = before.filter((w) => !own.has(w.toLocaleLowerCase()) && !after.has(w.toLocaleLowerCase()));
			const named = new Set(picks.flatMap(({ choice }) => choice.effect.dropsOut.map((w) => w.toLocaleLowerCase())));
			if (out.length !== named.size || out.some((w) => !named.has(w.toLocaleLowerCase())))
				return compete(picks[0]!.fix.key, picks[0]!.fix.word);
		}
	}
	return { ok: true };
}