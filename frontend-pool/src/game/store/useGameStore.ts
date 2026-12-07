import { create } from 'zustand';
import type { CardInstance, GameSettlementResult, PlayerGameView, VisualCardGroup } from '../types/game';
import { evaluateCardGroup, getCardScore } from '../rules/clientValidator';
import {
  autoMergeDrawnCards,
  buildSmartSortedGroups,
  orderGroupsValidLeft,
  preferOptimalGrouping,
  sortMeldCards,
} from '../rules/autoMeld';
import {
  clearActiveSessionLocal,
  clearPersistedCardGroups,
  getOrCreatePlayerId,
  persistActiveSession,
  persistCardGroups,
  readPersistedActiveTable,
  readPersistedCardGroups,
  readPersistedDisplayName,
  readPersistedLastConfig,
} from '../utils/sessionResume';
import { persistAvatarId, readOrCreateAvatarId } from '../utils/avatarUtils';
import { getCloseUrl, getCurrencyCode, getLangCode, type SessionInvalidDetail } from '../utils/authClient';
import type { InsufficientBalanceInfo } from '../components/InsufficientBalanceModal';

export interface DrawVisualStage {
  cardId: string;
  phase: 'FLYING' | 'RIGHT_HOLD';
  stagedGroups: VisualCardGroup[];
}

interface GameStoreState {
  tableId: string;
  playerId: string;
  displayName: string;
  avatarId: string;
  connectionStatus: 'DISCONNECTED' | 'CONNECTING' | 'CONNECTED' | 'RECONNECTING';
  hasJoinedTable: boolean;
  gameState: PlayerGameView | null;
  gameSettlement: GameSettlementResult | null;
  groups: VisualCardGroup[];
  selectedCardIds: string[];
  isDeclareModalOpen: boolean;
  errorMessage: string | null;
  lastEventMessage: string | null;
  lastGameConfig: {
    rulesetId: string;
    entryFee: number;
    maxPlayers: number;
  } | null;
  autoMatchmakePending: boolean;
  lastKnownHand: CardInstance[];
  /** Soft-reconnect in progress (waiting for first GAME_VIEW). */
  resumePending: boolean;
  dealInProgress: boolean;
  /** In-memory only: marks a fresh lobby/table transition so DealAnimation plays even if first GAME_VIEW arrives right as IN_PROGRESS (cleared on F5 refresh). */
  pendingFreshDealTableId: string | null;
  /** Client timestamp (ms) when the latest IN_PROGRESS view arrived, for skew-free deal elapsed calculation. */
  dealViewReceivedAtMs: number | null;
  walletBalance: number | null;
  currency: string;
  lang: string;
  closeUrl: string | null;
  sessionInvalidInfo: SessionInvalidDetail | null;
  simulatedLandscape: boolean;
  simulatedFlipped: boolean;
  pendingDiscardOverlay: { cardId: string; prevTopDiscard: CardInstance | null } | null;
  autoSequenceEnabled: boolean;
  drawStage: DrawVisualStage | null;
  startAfterDropQueued: boolean;
  tableTransitionMessage: string | null;
  insufficientBalanceInfo: InsufficientBalanceInfo | null;

  // Actions
  setWalletBalance: (balance: number | null) => void;
  setSimulatedLandscape: (enabled: boolean) => void;
  toggleSimulatedFlipped: () => void;
  toggleAutoSequence: () => boolean;
  setPendingDiscardOverlay: (overlay: { cardId: string; prevTopDiscard: CardInstance | null } | null) => void;
  advanceDrawStageToHold: (cardId: string) => void;
  clearDrawStage: (cardId?: string) => void;
  setLaunchMeta: (meta: { currency?: string | null; lang?: string | null; closeUrl?: string | null }) => void;
  setSessionInvalidInfo: (info: SessionInvalidDetail | null) => void;
  setConnectionStatus: (status: 'DISCONNECTED' | 'CONNECTING' | 'CONNECTED' | 'RECONNECTING') => void;
  setSession: (tableId: string, playerId: string, displayName: string) => void;
  switchTableSession: (tableId: string) => void;
  setDisplayName: (displayName: string) => void;
  setAvatarId: (avatarId: string) => void;
  setHasJoinedTable: (joined: boolean) => void;
  setDealInProgress: (inProgress: boolean) => void;
  setPendingFreshDealTableId: (tableId: string | null) => void;
  leaveTable: () => void;
  setGameSettlement: (settlement: GameSettlementResult | null) => void;
  setResumePending: (pending: boolean) => void;
  clearResumeOnGameOver: () => void;
  setLastGameConfig: (config: { rulesetId: string; entryFee: number; maxPlayers: number } | null) => void;
  setAutoMatchmakePending: (pending: boolean) => void;
  updateGameState: (view: PlayerGameView) => void;
  toggleSelectCard: (cardId: string) => void;
  clearSelection: () => void;
  groupSelectedCards: () => void;
  moveCardsToGroup: (cardIds: string[], targetGroupId: string | 'NEW') => void;
  ungroupCard: (cardId: string) => void;
  autoSortHand: () => void;
  setDeclareModalOpen: (open: boolean) => void;
  setErrorMessage: (msg: string | null) => void;
  setLastEventMessage: (msg: string | null) => void;
  setStartAfterDropQueued: (queued: boolean) => void;
  setTableTransitionMessage: (msg: string | null) => void;
  setInsufficientBalanceInfo: (info: InsufficientBalanceInfo | null) => void;
}

const AUTO_SEQUENCE_KEY = 'rummy_auto_sequence';

function readAutoSequencePref(): boolean {
  try {
    return typeof localStorage === 'undefined' || localStorage.getItem(AUTO_SEQUENCE_KEY) !== '0';
  } catch {
    return true;
  }
}

function buildVisualGroup(
  id: string,
  cards: CardInstance[],
  wildJoker: CardInstance | null,
  sortCards: boolean,
  rulesetId?: string,
): VisualCardGroup {
  const groupType = evaluateCardGroup(cards, wildJoker, rulesetId);
  const ordered = sortCards ? sortMeldCards(cards, groupType, wildJoker) : cards;
  return {
    id,
    cards: ordered,
    groupType,
    deadwoodPoints: ordered.reduce((acc, c) => acc + getCardScore(c, wildJoker), 0),
  };
}

/**
 * Places a newly drawn card on the far-right group first (inside the rightmost loose group,
 * or as a new rightmost slot when the rightmost group is already a valid meld) before auto-arranging.
 */
function buildStagedRightGroups(
  existingGroups: VisualCardGroup[],
  drawnCard: CardInstance,
  wildJoker: CardInstance | null,
  autoSequenceEnabled: boolean,
  rulesetId?: string,
): VisualCardGroup[] {
  const cloned = existingGroups.map((g) => ({
    ...g,
    cards: [...g.cards],
  }));
  const lastIdx = cloned.length - 1;
  const canReuseRightGroup =
    lastIdx >= 0 &&
    cloned[lastIdx].groupType === 'INVALID' &&
    !cloned[lastIdx].id.startsWith('grp_jokers_') &&
    (autoSequenceEnabled || cloned[lastIdx].id.startsWith('grp_draw_pool_'));
  if (canReuseRightGroup) {
    const last = cloned[lastIdx];
    cloned[lastIdx] = buildVisualGroup(last.id, [...last.cards, drawnCard], wildJoker, false, rulesetId);
    return cloned;
  }
  cloned.push(buildVisualGroup(`grp_draw_stage_${drawnCard.instanceId}`, [drawnCard], wildJoker, false, rulesetId));
  return cloned;
}

function organizeHandIntoGroups(
  existingGroups: VisualCardGroup[],
  hand: CardInstance[] | undefined | null,
  wildJoker: CardInstance | null,
  autoSequenceEnabled = true,
  rulesetId?: string,
): VisualCardGroup[] {
  if (!hand || hand.length === 0) {
    return [];
  }

  const handMap = new Map<string, CardInstance>();
  hand.forEach(c => handMap.set(c.instanceId, c));

  const newGroups: VisualCardGroup[] = [];
  const claimed = new Set<string>();
  let existingCardCount = 0;

  // Preserve existing user groups where possible
  for (const g of existingGroups) {
    existingCardCount += g.cards.length;
    const validCards: CardInstance[] = [];
    for (const c of g.cards) {
      if (handMap.has(c.instanceId)) {
        validCards.push(handMap.get(c.instanceId)!);
        claimed.add(c.instanceId);
      }
    }
    if (validCards.length > 0) {
      newGroups.push(buildVisualGroup(g.id, validCards, wildJoker, autoSequenceEnabled, rulesetId));
    }
  }

  // Fresh deal with Auto Sort enabled -> automatically sort & form sequences immediately on arrival
  if (newGroups.length === 0 && autoSequenceEnabled) {
    return buildSmartSortedGroups(hand, wildJoker, rulesetId);
  }

  // Any newly drawn or unclaimed cards auto-sequence if enabled (preserving already-valid melds)
  const unassigned: CardInstance[] = [];
  for (const c of hand) {
    if (!claimed.has(c.instanceId)) {
      unassigned.push(c);
    }
  }

  if (unassigned.length > 0) {
    if (autoSequenceEnabled && newGroups.length > 0) {
      return autoMergeDrawnCards(newGroups, unassigned, wildJoker, rulesetId);
    }
    const lastIdx = newGroups.length - 1;
    if (
      lastIdx >= 0 &&
      newGroups[lastIdx].groupType === 'INVALID' &&
      newGroups[lastIdx].id.startsWith('grp_draw_pool_')
    ) {
      const last = newGroups[lastIdx];
      newGroups[lastIdx] = buildVisualGroup(
        last.id,
        [...last.cards, ...unassigned],
        wildJoker,
        false,
        rulesetId,
      );
    } else {
      newGroups.push(
        buildVisualGroup(
          `grp_draw_pool_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 5)}`,
          unassigned,
          wildJoker,
          false,
          rulesetId,
        ),
      );
    }
  }

  const hadRemovedCards = existingCardCount > claimed.size;
  return newGroups.length > 0
    ? (autoSequenceEnabled
        ? (hadRemovedCards
            ? preferOptimalGrouping(newGroups, wildJoker, rulesetId)
            : orderGroupsValidLeft(newGroups))
        : newGroups)
    : [
        {
          id: 'grp_default',
          cards: hand,
          groupType: evaluateCardGroup(hand, wildJoker, rulesetId),
          deadwoodPoints: hand.reduce((acc, c) => acc + getCardScore(c, wildJoker), 0),
        },
      ];
}

const getStoredPlayerId = (): string => getOrCreatePlayerId();

const initialDisplayName = readPersistedDisplayName() || 'RoyalAce';
const initialLastConfig = readPersistedLastConfig();
const initialActiveTable = readPersistedActiveTable() || 'TBL_ROYAL_01';
const initialGroups = readPersistedCardGroups(initialActiveTable) || [];

/** Backend CardInstance may nest suit/rank under `card` and use `deckNumber`. */
function normalizeCard(raw: unknown): CardInstance {
  if (!raw || typeof raw !== 'object') {
    return {
      instanceId: '',
      suit: 'NONE',
      rank: 'JOKER',
      deckIndex: 1,
      printedJoker: false,
    };
  }
  const c = raw as Record<string, unknown>;
  const nested = (c.card as Record<string, unknown> | undefined) ?? {};
  return {
    instanceId: String(c.instanceId ?? ''),
    suit: (c.suit ?? nested.suit ?? 'NONE') as CardInstance['suit'],
    rank: (c.rank ?? nested.rank ?? 'JOKER') as CardInstance['rank'],
    deckIndex: Number(c.deckIndex ?? c.deckNumber ?? 1),
    printedJoker: Boolean(c.printedJoker ?? nested.printedJoker ?? false),
  };
}

function normalizeHand(hand: unknown[] | undefined | null): CardInstance[] {
  if (!hand || !Array.isArray(hand)) return [];
  return hand.map(normalizeCard).filter((c) => !!c.instanceId);
}

export const useGameStore = create<GameStoreState>((set, get) => ({
  tableId: initialActiveTable,
  playerId: getStoredPlayerId(),
  displayName: initialDisplayName,
  avatarId: readOrCreateAvatarId(),
  connectionStatus: 'DISCONNECTED',
  hasJoinedTable: false,
  gameState: null,
  gameSettlement: null,
  groups: initialGroups,
  selectedCardIds: [],
  isDeclareModalOpen: false,
  errorMessage: null,
  lastEventMessage: null,
  lastGameConfig: initialLastConfig,
  autoMatchmakePending: false,
  lastKnownHand: [],
  resumePending: false,
  dealInProgress: false,
  pendingFreshDealTableId: null,
  dealViewReceivedAtMs: null,
  walletBalance: null,
  currency: getCurrencyCode(),
  lang: getLangCode(),
  closeUrl: getCloseUrl(),
  sessionInvalidInfo: null,
  simulatedLandscape: false,
  simulatedFlipped: false,
  pendingDiscardOverlay: null,
  autoSequenceEnabled: readAutoSequencePref(),
  drawStage: null,
  startAfterDropQueued: false,
  tableTransitionMessage: null,
  insufficientBalanceInfo: null,

  setWalletBalance: (balance) => set({ walletBalance: balance }),
  setSimulatedLandscape: (enabled) =>
    set((state) => (
      enabled
        ? (state.simulatedLandscape ? state : { simulatedLandscape: true })
        : (state.simulatedLandscape || state.simulatedFlipped
            ? { simulatedLandscape: false, simulatedFlipped: false }
            : state)
    )),
  toggleSimulatedFlipped: () =>
    set((state) => ({ simulatedFlipped: !state.simulatedFlipped })),
  toggleAutoSequence: () => {
    const next = !get().autoSequenceEnabled;
    try {
      if (typeof localStorage !== 'undefined') {
        localStorage.setItem(AUTO_SEQUENCE_KEY, next ? '1' : '0');
      }
    } catch {
      // ignore storage quota errors
    }
    set({ autoSequenceEnabled: next, drawStage: null });
    if (next) {
      get().autoSortHand();
    }
    return next;
  },
  setPendingDiscardOverlay: (overlay) => set({ pendingDiscardOverlay: overlay }),
  advanceDrawStageToHold: (cardId) =>
    set((state) =>
      state.drawStage && state.drawStage.cardId === cardId && state.drawStage.phase === 'FLYING'
        ? { drawStage: { ...state.drawStage, phase: 'RIGHT_HOLD' } }
        : state
    ),
  clearDrawStage: (cardId) =>
    set((state) =>
      !state.drawStage || (cardId && state.drawStage.cardId !== cardId)
        ? state
        : { drawStage: null }
    ),
  setLaunchMeta: (meta) =>
    set((state) => ({
      currency: meta.currency ? meta.currency : state.currency,
      lang: meta.lang ? meta.lang : state.lang,
      closeUrl: meta.closeUrl !== undefined ? (meta.closeUrl || state.closeUrl) : state.closeUrl,
    })),
  setSessionInvalidInfo: (info) => set({ sessionInvalidInfo: info }),

  setConnectionStatus: (status) => set({ connectionStatus: status }),

  setSession: (tableId, playerId, displayName) => {
    const { lastGameConfig } = get();
    persistActiveSession({ tableId, playerId, displayName, lastGameConfig });
    set({ tableId, playerId, displayName });
  },

  switchTableSession: (nextTableId) => {
    const { playerId, displayName, lastGameConfig } = get();
    clearPersistedCardGroups();
    persistActiveSession({ tableId: nextTableId, playerId, displayName, lastGameConfig });
    set({
      tableId: nextTableId,
      hasJoinedTable: true,
      resumePending: true,
      dealInProgress: false,
      pendingFreshDealTableId: nextTableId,
      dealViewReceivedAtMs: null,
      pendingDiscardOverlay: null,
      drawStage: null,
      gameState: null,
      gameSettlement: null,
      groups: [],
      selectedCardIds: [],
      isDeclareModalOpen: false,
      errorMessage: null,
      lastEventMessage: null,
      lastKnownHand: [],
      startAfterDropQueued: false,
    });
  },

  setDisplayName: (displayName) => {
    try {
      localStorage.setItem('rummy_display_name', displayName);
      sessionStorage.setItem('rummy_display_name', displayName);
    } catch {
      // ignore
    }
    set({ displayName });
  },

  setAvatarId: (avatarId) => {
    persistAvatarId(avatarId);
    set({ avatarId });
  },

  setHasJoinedTable: (joined) => set({ hasJoinedTable: joined }),

  setDealInProgress: (inProgress) => set({ dealInProgress: inProgress }),

  setPendingFreshDealTableId: (tableId) => set({ pendingFreshDealTableId: tableId }),

  setGameSettlement: (settlement) => set({ gameSettlement: settlement }),

  setResumePending: (pending) => set({ resumePending: pending }),

  clearResumeOnGameOver: () => {
    clearActiveSessionLocal();
  },

  setLastGameConfig: (config) => {
    if (config) {
      try {
        localStorage.setItem('rummy_last_game_config', JSON.stringify(config));
        sessionStorage.setItem('rummy_last_game_config', JSON.stringify(config));
      } catch {
        // ignore
      }
    }
    set({ lastGameConfig: config });
  },

  setAutoMatchmakePending: (pending) => set({ autoMatchmakePending: pending }),

  leaveTable: () => {
    clearActiveSessionLocal();
    set({
      hasJoinedTable: false,
      resumePending: false,
      dealInProgress: false,
      pendingFreshDealTableId: null,
      dealViewReceivedAtMs: null,
      pendingDiscardOverlay: null,
      drawStage: null,
      gameState: null,
      gameSettlement: null,
      groups: [],
      selectedCardIds: [],
      isDeclareModalOpen: false,
      errorMessage: null,
      lastEventMessage: null,
      lastKnownHand: [],
      startAfterDropQueued: false,
      tableTransitionMessage: null,
    });
  },

  updateGameState: (view) => {
    const {
      groups,
      selectedCardIds,
      lastKnownHand,
      gameState: prevGameState,
      autoSequenceEnabled,
      lastGameConfig,
    } = get();
    const hand = normalizeHand(view.hand || []);
    const cutJoker = view.cutJoker ? normalizeCard(view.cutJoker) : null;
    const topDiscard = view.topDiscard ? normalizeCard(view.topDiscard) : null;
    const discardHistory = (view.discardHistory || []).map(normalizeCard);
    const opponents = (view.opponents || []).map((opp) => ({
      ...opp,
      hand: normalizeHand(opp.hand || []),
    }));
    const winningGroups = (view.winningGroups || []).map((wg) => ({
      ...wg,
      cards: normalizeHand(wg.cards || []),
    }));

    // If deal changed or new game started, clear previous deal's groups and state
    const isNewDealOrGame = Boolean(
      (prevGameState?.gameId && view.gameId && prevGameState.gameId !== view.gameId) ||
      (prevGameState?.dealNumber && view.dealNumber && prevGameState.dealNumber !== view.dealNumber) ||
      (prevGameState?.gameStatus === 'COMPLETED' && (view.gameStatus === 'IN_PROGRESS' || view.gameStatus === 'DEALING'))
    );
    if (isNewDealOrGame) {
      clearPersistedCardGroups();
    }

    // Cache the most recent valid hand (>= 10 cards) so drops/showdown never lose cards
    const currentLastKnown = isNewDealOrGame ? [] : (lastKnownHand || []);
    const nextLastKnown = hand.length >= 10 ? hand : currentLastKnown;

    // If viewer hand is cleared (e.g. dropped), recover cards at showdown
    const effectiveHand =
      hand.length === 0 && (view.gameStatus === 'COMPLETED' || view.gameStatus === 'SHOWDOWN') && nextLastKnown.length > 0
        ? nextLastKnown
        : hand;

    const normalizedView: PlayerGameView = {
      ...view,
      hand: effectiveHand,
      opponents,
      winningGroups,
      cutJoker,
      topDiscard,
      discardHistory,
      turnPhase: view.turnPhase,
      drawnCardInstanceId: view.drawnCardInstanceId ?? null,
      isDrawnFromDiscard: Boolean(view.isDrawnFromDiscard),
    };

    // If in-memory groups is empty or came from previous game/deal, try restoring from storage
    const restoredGroups = !isNewDealOrGame && groups.length === 0
      ? (readPersistedCardGroups(view.tableId, view.gameId, view.dealNumber) || [])
      : [];

    const effectiveExistingGroups = isNewDealOrGame
      ? []
      : groups.length > 0
        ? groups
        : restoredGroups;

    const effectiveRulesetId = view.rulesetId ?? lastGameConfig?.rulesetId;
    const updatedGroups =
      hand.length === 0
        ? (effectiveExistingGroups.length > 0
            ? effectiveExistingGroups
            : organizeHandIntoGroups([], nextLastKnown, cutJoker, autoSequenceEnabled, effectiveRulesetId))
        : organizeHandIntoGroups(effectiveExistingGroups, hand, cutJoker, autoSequenceEnabled, effectiveRulesetId);

    const handIds = new Set(effectiveHand.map((c) => c.instanceId));
    const viewerDropped = view.viewerStatus === 'DROPPED' && (view.gameStatus === 'IN_PROGRESS' || view.gameStatus === 'SHOWDOWN');
    const nextSelected = isNewDealOrGame || viewerDropped ? [] : selectedCardIds.filter((id) => handIds.has(id));

    const isTournamentOver =
      view.gameStatus === 'ABORTED' ||
      (view.gameStatus === 'COMPLETED' && (!view.eliminationThreshold || !!view.tournamentWinnerId));

    if (isTournamentOver) {
      clearActiveSessionLocal();
      clearPersistedCardGroups();
    } else if (
      view.gameStatus === 'IN_PROGRESS' &&
      updatedGroups.length > 0 &&
      !viewerDropped
    ) {
      persistCardGroups(view.tableId, view.gameId, updatedGroups, undefined, view.dealNumber);
    }

    const prevPhase = prevGameState?.turnPhase;
    const nextPhase = normalizedView.turnPhase;
    const isSelfTurnDraw = Boolean(
      !isNewDealOrGame &&
      !get().dealInProgress &&
      !viewerDropped &&
      prevGameState &&
      prevGameState.gameStatus === 'IN_PROGRESS' &&
      normalizedView.gameStatus === 'IN_PROGRESS' &&
      prevGameState.tableId === normalizedView.tableId &&
      prevGameState.gameId === normalizedView.gameId &&
      (prevGameState.dealNumber ?? 1) === (normalizedView.dealNumber ?? 1) &&
      (normalizedView.isMyTurn || normalizedView.activePlayerId === get().playerId) &&
      (prevPhase === 'AWAITING_DRAW' || prevPhase === 'DRAW') &&
      (nextPhase === 'AWAITING_DISCARD' || nextPhase === 'DISCARD') &&
      effectiveExistingGroups.length > 0
    );

    let nextDrawStage: DrawVisualStage | null = null;
    if (isSelfTurnDraw && prevGameState) {
      const prevHandIds = new Set(prevGameState.hand.map((c) => c.instanceId));
      const preferredId = normalizedView.drawnCardInstanceId;
      const newlyAdded =
        (preferredId && effectiveHand.find((c) => c.instanceId === preferredId && !prevHandIds.has(c.instanceId))) ||
        (effectiveHand.length === prevGameState.hand.length + 1
          ? effectiveHand.find((c) => !prevHandIds.has(c.instanceId))
          : null);
      if (newlyAdded) {
        nextDrawStage = {
          cardId: newlyAdded.instanceId,
          phase: 'FLYING',
          stagedGroups: buildStagedRightGroups(
            effectiveExistingGroups,
            newlyAdded,
            cutJoker,
            get().autoSequenceEnabled,
            effectiveRulesetId,
          ),
        };
      }
    }

    const curDrawStage = get().drawStage;
    const resolvedDrawStage = nextDrawStage
      ? nextDrawStage
      : (
          curDrawStage &&
          !isNewDealOrGame &&
          !viewerDropped &&
          normalizedView.gameStatus === 'IN_PROGRESS' &&
          (nextPhase === 'AWAITING_DISCARD' || nextPhase === 'DISCARD') &&
          prevPhase === nextPhase &&
          handIds.has(curDrawStage.cardId)
        )
        ? curDrawStage
        : null;

    set({
      gameState: normalizedView,
      groups: updatedGroups,
      selectedCardIds: nextSelected,
      isDeclareModalOpen: isNewDealOrGame || viewerDropped ? false : get().isDeclareModalOpen,
      lastKnownHand: nextLastKnown,
      dealViewReceivedAtMs: view.gameStatus === 'IN_PROGRESS' ? Date.now() : null,
      pendingDiscardOverlay: isNewDealOrGame || view.gameStatus !== 'IN_PROGRESS' ? null : get().pendingDiscardOverlay,
      drawStage: resolvedDrawStage,
      resumePending: false,
      tableTransitionMessage: null,
      startAfterDropQueued:
        !isNewDealOrGame && normalizedView.gameStatus === 'IN_PROGRESS' && viewerDropped
          ? get().startAfterDropQueued
          : false,
    });
  },

  toggleSelectCard: (cardId) => {
    const { selectedCardIds, gameState } = get();
    if (gameState?.viewerStatus === 'DROPPED') return;
    if (selectedCardIds.includes(cardId)) {
      set({ selectedCardIds: selectedCardIds.filter(id => id !== cardId) });
    } else {
      set({ selectedCardIds: [...selectedCardIds, cardId] });
    }
  },

  clearSelection: () => set({ selectedCardIds: [] }),

  groupSelectedCards: () => {
    const { selectedCardIds, groups, gameState, autoSequenceEnabled, tableId } = get();
    if (gameState?.viewerStatus === 'DROPPED') return;
    if (selectedCardIds.length === 0) return;

    const selectedSet = new Set(selectedCardIds);
    const selectedCards: CardInstance[] = [];
    const remainingGroups: VisualCardGroup[] = [];
    const wildJoker = gameState?.cutJoker ?? null;

    for (const g of groups) {
      const keptCards: CardInstance[] = [];
      for (const c of g.cards) {
        if (selectedSet.has(c.instanceId)) {
          selectedCards.push(c);
        } else {
          keptCards.push(c);
        }
      }
      if (keptCards.length > 0) {
        remainingGroups.push(buildVisualGroup(g.id, keptCards, wildJoker, autoSequenceEnabled, gameState?.rulesetId));
      }
    }

    if (selectedCards.length > 0) {
      remainingGroups.push(
        buildVisualGroup('grp_' + Date.now(), selectedCards, wildJoker, autoSequenceEnabled, gameState?.rulesetId),
      );
    }

    const orderedGroups = autoSequenceEnabled ? orderGroupsValidLeft(remainingGroups) : remainingGroups;
    const activeTable = gameState?.tableId || tableId;
    const activeGame = gameState?.gameId;
    if (activeTable && orderedGroups.length > 0) {
      persistCardGroups(activeTable, activeGame, orderedGroups, undefined, gameState?.dealNumber);
    }

    set({ groups: orderedGroups, selectedCardIds: [], drawStage: null });
  },

  moveCardsToGroup: (cardIds, targetGroupId) => {
    const { groups, gameState, tableId, autoSequenceEnabled } = get();
    if (gameState?.viewerStatus === 'DROPPED') return;
    if (!cardIds.length) return;

    const movingSet = new Set(cardIds);
    const movingCards: CardInstance[] = [];
    const remainingGroups: VisualCardGroup[] = [];
    const wildJoker = gameState?.cutJoker ?? null;

    for (const g of groups) {
      const keptCards: CardInstance[] = [];
      for (const c of g.cards) {
        if (movingSet.has(c.instanceId)) {
          movingCards.push(c);
        } else {
          keptCards.push(c);
        }
      }
      if (keptCards.length > 0) {
        remainingGroups.push(buildVisualGroup(g.id, keptCards, wildJoker, autoSequenceEnabled, gameState?.rulesetId));
      }
    }

    if (movingCards.length === 0) return;

    if (targetGroupId === 'NEW') {
      remainingGroups.push(
        buildVisualGroup(
          'grp_' + Date.now() + '_' + Math.random().toString(36).substring(2, 5),
          movingCards,
          wildJoker,
          autoSequenceEnabled,
          gameState?.rulesetId,
        ),
      );
    } else {
      let found = false;
      for (let i = 0; i < remainingGroups.length; i++) {
        if (remainingGroups[i].id === targetGroupId) {
          const nextCards = [...remainingGroups[i].cards, ...movingCards];
          remainingGroups[i] = buildVisualGroup(
            remainingGroups[i].id,
            nextCards,
            wildJoker,
            autoSequenceEnabled,
            gameState?.rulesetId,
          );
          found = true;
          break;
        }
      }
      // Target vanished (e.g. emptied while dragging) — create new group
      if (!found) {
        remainingGroups.push(
          buildVisualGroup(
            targetGroupId.startsWith('grp_') ? targetGroupId : 'grp_' + Date.now(),
            movingCards,
            wildJoker,
            autoSequenceEnabled,
            gameState?.rulesetId,
          ),
        );
      }
    }

    const orderedGroups = autoSequenceEnabled ? orderGroupsValidLeft(remainingGroups) : remainingGroups;
    const activeTable = gameState?.tableId || tableId;
    const activeGame = gameState?.gameId;
    if (activeTable && orderedGroups.length > 0) {
      persistCardGroups(activeTable, activeGame, orderedGroups, undefined, gameState?.dealNumber);
    }

    set({ groups: orderedGroups, selectedCardIds: [], drawStage: null });
  },

  ungroupCard: (cardId) => {
    const { groups, gameState, tableId, autoSequenceEnabled } = get();
    let targetCard: CardInstance | null = null;
    const nextGroups: VisualCardGroup[] = [];
    const wildJoker = gameState?.cutJoker ?? null;

    for (const g of groups) {
      const kept = g.cards.filter(c => {
        if (c.instanceId === cardId) {
          targetCard = c;
          return false;
        }
        return true;
      });
      if (kept.length > 0) {
        nextGroups.push(buildVisualGroup(g.id, kept, wildJoker, autoSequenceEnabled, gameState?.rulesetId));
      }
    }

    if (targetCard) {
      nextGroups.push({
        id: 'grp_' + Date.now(),
        cards: [targetCard],
        groupType: 'INVALID',
        deadwoodPoints: getCardScore(targetCard, wildJoker),
      });
    }

    const orderedGroups = autoSequenceEnabled ? orderGroupsValidLeft(nextGroups) : nextGroups;
    const activeTable = gameState?.tableId || tableId;
    const activeGame = gameState?.gameId;
    if (activeTable && orderedGroups.length > 0) {
      persistCardGroups(activeTable, activeGame, orderedGroups, undefined, gameState?.dealNumber);
    }

    set({ groups: orderedGroups, drawStage: null });
  },

  autoSortHand: () => {
    const { gameState, tableId, lastGameConfig } = get();
    if (gameState?.viewerStatus === 'DROPPED') return;
    const hand = gameState?.hand;
    if (!hand || !hand.length) return;

    const newGroups = buildSmartSortedGroups(
      hand,
      gameState.cutJoker,
      gameState.rulesetId ?? lastGameConfig?.rulesetId,
    );

    const activeTable = gameState?.tableId || tableId;
    const activeGame = gameState?.gameId;
    if (activeTable) {
      persistCardGroups(activeTable, activeGame, newGroups, true, gameState?.dealNumber);
    }

    set({ groups: newGroups, selectedCardIds: [], drawStage: null });
  },

  setDeclareModalOpen: (open) => set({ isDeclareModalOpen: open }),
  setErrorMessage: (msg) => set({ errorMessage: msg }),
  setLastEventMessage: (msg) => set({ lastEventMessage: msg }),
  setStartAfterDropQueued: (queued) => set({ startAfterDropQueued: queued }),
  setTableTransitionMessage: (msg) => set({ tableTransitionMessage: msg }),
  setInsufficientBalanceInfo: (info) => set({ insufficientBalanceInfo: info }),
}));

if (typeof window !== 'undefined') {
  (window as unknown as { __GAME_STORE__: typeof useGameStore }).__GAME_STORE__ = useGameStore;
}

