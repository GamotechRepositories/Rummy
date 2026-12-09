import React, { useEffect, useState } from 'react';
import { useGameStore } from '../store/useGameStore';
import { socketClient } from '../websocket/GameSocketClient';
import confetti from 'canvas-confetti';
import {
  RotateCcw,
  LogOut,
  AlertCircle,
  Layers,
  Sparkles,
  Trophy,
} from 'lucide-react';
import { soundEngine } from '../audio/soundEngine';
import { getApiBaseUrl } from '../utils/apiConfig';
import { authFetch } from '../utils/authClient';
import { SoundToggle } from './SoundToggle';
import { FullscreenToggle } from './FullscreenToggle';
import { CardView } from './CardView';
import type { CardInstance, GroupValidationType } from '../types/game';
import { evaluateCardGroup, getCardScore, isJoker } from '../rules/clientValidator';
import { photoForCharacter, getAvatarForPlayer } from '../utils/avatarUtils';
import { useModalScroll } from '../hooks/useModalScroll';
import { cancelQuickMatch, startQuickMatchFromTable } from '../utils/quickMatch';

interface GameResultModalProps {
  isOpen: boolean;
  onOpenScoreboard?: () => void;
}

const GROUP_CONFIG: Record<GroupValidationType, { label: string; color: string; bg: string }> = {
  PURE_SEQUENCE: { label: 'Pure', color: '#34d399', bg: 'rgba(52, 211, 153, 0.15)' },
  IMPURE_SEQUENCE: { label: 'Impure', color: '#fbbf24', bg: 'rgba(251, 191, 36, 0.15)' },
  SET: { label: 'Set', color: '#60a5fa', bg: 'rgba(96, 165, 250, 0.15)' },
  INVALID: { label: 'Cards', color: '#f87171', bg: 'rgba(248, 113, 113, 0.12)' },
};

const SUIT_ORDER: Record<string, number> = { SPADES: 0, HEARTS: 1, CLUBS: 2, DIAMONDS: 3, NONE: 4 };
const RANK_ORDER: Record<string, number> = {
  ACE: 1,
  TWO: 2,
  THREE: 3,
  FOUR: 4,
  FIVE: 5,
  SIX: 6,
  SEVEN: 7,
  EIGHT: 8,
  NINE: 9,
  TEN: 10,
  JACK: 11,
  QUEEN: 12,
  KING: 13,
  JOKER: 14,
};

interface ShowdownGroup {
  type: GroupValidationType;
  cards: CardInstance[];
  pts: number;
}

function formatAmount(value: number): string {
  const rounded = Math.round(value * 100) / 100;
  return rounded.toLocaleString('en-IN', {
    minimumFractionDigits: Number.isInteger(rounded) ? 0 : 2,
    maximumFractionDigits: 2,
  });
}

function shortTableRef(tableId?: string | null): string {
  if (!tableId) return 'T1';
  const clean = tableId.replace(/[^a-zA-Z0-9]/g, '');
  return clean.length > 8 ? clean.slice(-8).toUpperCase() : clean.toUpperCase();
}

function WinnerWreathBadge({ label, badgeRank }: { label: string; badgeRank: string }) {
  return (
    <div className="jw-winner-emblem" aria-label={label}>
      <svg
        viewBox="0 0 88 54"
        fill="none"
        aria-hidden="true"
        className="jw-winner-wreath-svg"
      >
        <path
          d="M36 9.5L39.5 4L44 8.5L48.5 4L52 9.5V13.5H36V9.5Z"
          fill="#fbbf24"
          stroke="#78350f"
          strokeWidth="1"
        />
        <path
          d="M27 44C17 40 12 31 13 21C14 14 19 9 25 7C21 12 20 18 22 25C24 31 28 36 34 39"
          stroke="#f6dc8a"
          strokeWidth="2.4"
          strokeLinecap="round"
        />
        <path
          d="M61 44C71 40 76 31 75 21C74 14 69 9 63 7C67 12 68 18 66 25C64 31 60 36 54 39"
          stroke="#f6dc8a"
          strokeWidth="2.4"
          strokeLinecap="round"
        />
        <circle cx="15" cy="24" r="2.2" fill="#f6dc8a" />
        <circle cx="17" cy="15" r="2.2" fill="#f6dc8a" />
        <circle cx="19" cy="34" r="2.2" fill="#f6dc8a" />
        <circle cx="73" cy="24" r="2.2" fill="#f6dc8a" />
        <circle cx="71" cy="15" r="2.2" fill="#f6dc8a" />
        <circle cx="69" cy="34" r="2.2" fill="#f6dc8a" />
      </svg>
      <div className="jw-winner-text">
        <span className="jw-winner-rank">{badgeRank}</span>
        <span className="jw-winner-label">{label}</span>
      </div>
    </div>
  );
}

function CutJokerJesterIcon() {
  return (
    <svg
      viewBox="0 0 24 24"
      fill="none"
      aria-hidden="true"
      className="jw-joker-cap-svg"
    >
      <path
        d="M4 17.5C4.5 11.5 7.2 8.2 9.5 11.2L12 5.5L14.5 11.2C16.8 8.2 19.5 11.5 20 17.5H4Z"
        fill="#fbbf24"
      />
      <rect x="4" y="18.2" width="16" height="2.4" rx="1.2" fill="#d97706" />
      <circle cx="4" cy="10" r="1.7" fill="#ef4444" />
      <circle cx="12" cy="4" r="1.8" fill="#fef08a" />
      <circle cx="20" cy="10" r="1.7" fill="#ef4444" />
    </svg>
  );
}

/**
 * Orders cards inside a showdown group sequentially for clear, professional visual display.
 */
function sortGroupCardsForDisplay(
  cards: CardInstance[],
  type: GroupValidationType,
  wildJoker: CardInstance | null
): CardInstance[] {
  if (!cards || cards.length <= 1) return cards;

  if (type === 'PURE_SEQUENCE') {
    // Pure sequence: all cards share the same suit. Determine if Ace is low (A-2-3) or high (Q-K-A).
    const hasAce = cards.some((c) => c.rank === 'ACE');
    const hasLow = cards.some((c) => c.rank === 'TWO' || c.rank === 'THREE');
    return [...cards].sort((a, b) => {
      const rankA = hasAce && hasLow && a.rank === 'ACE' ? 1 : (RANK_ORDER[a.rank] ?? 99);
      const rankB = hasAce && hasLow && b.rank === 'ACE' ? 1 : (RANK_ORDER[b.rank] ?? 99);
      return rankA - rankB;
    });
  }

  if (type === 'IMPURE_SEQUENCE') {
    const naturals: CardInstance[] = [];
    const jokers: CardInstance[] = [];
    for (const c of cards) {
      if (isJoker(c, wildJoker)) {
        jokers.push(c);
      } else {
        naturals.push(c);
      }
    }

    if (naturals.length === 0) return cards;

    const hasAce = naturals.some((c) => c.rank === 'ACE');
    const hasLow = naturals.some((c) => c.rank === 'TWO' || c.rank === 'THREE');
    const getVal = (c: CardInstance) => (hasAce && hasLow && c.rank === 'ACE' ? 1 : (RANK_ORDER[c.rank] ?? 99));

    naturals.sort((a, b) => getVal(a) - getVal(b));

    const minVal = getVal(naturals[0]);
    const maxVal = getVal(naturals[naturals.length - 1]);

    const result: CardInstance[] = [];
    const naturalMap = new Map<number, CardInstance>();
    for (const n of naturals) {
      naturalMap.set(getVal(n), n);
    }

    const jokerQueue = [...jokers];
    for (let r = minVal; r <= maxVal; r++) {
      if (naturalMap.has(r)) {
        result.push(naturalMap.get(r)!);
      } else if (jokerQueue.length > 0) {
        result.push(jokerQueue.shift()!);
      }
    }

    // Place remaining jokers at end
    while (jokerQueue.length > 0) {
      result.push(jokerQueue.shift()!);
    }

    return result;
  }

  if (type === 'SET') {
    // Set: Natural cards grouped together by suit, jokers at the end
    const naturals: CardInstance[] = [];
    const jokers: CardInstance[] = [];
    for (const c of cards) {
      if (isJoker(c, wildJoker)) {
        jokers.push(c);
      } else {
        naturals.push(c);
      }
    }
    naturals.sort((a, b) => (SUIT_ORDER[a.suit] ?? 99) - (SUIT_ORDER[b.suit] ?? 99));
    return [...naturals, ...jokers];
  }

  // INVALID: Sort by suit and rank for clean display
  return [...cards].sort((a, b) => {
    const s = (SUIT_ORDER[a.suit] ?? 99) - (SUIT_ORDER[b.suit] ?? 99);
    if (s !== 0) return s;
    return (RANK_ORDER[a.rank] ?? 99) - (RANK_ORDER[b.rank] ?? 99);
  });
}

/**
 * Organizes revealed player cards into simple Rummy groups matching the game table style.
 */
function autoGroupShowdownCards(
  cards: CardInstance[],
  wildJoker: CardInstance | null,
  isWinner: boolean,
  declaredGroups?: { cards: CardInstance[] }[],
  isRummy21 = false
): ShowdownGroup[] {
  // 1. If winner declared groups, use their exact declaration
  if (
    isWinner &&
    declaredGroups &&
    declaredGroups.length >= 2 &&
    declaredGroups.every((g) => g.cards && g.cards.length >= 2)
  ) {
    return declaredGroups.map((g) => {
      const type = evaluateCardGroup(g.cards, wildJoker, isRummy21 ? 'RUMMY_21' : 'POINTS_13');
      return {
        type,
        cards: sortGroupCardsForDisplay(g.cards, type, wildJoker),
        pts: 0,
      };
    });
  }

  if (!cards || cards.length === 0) return [];

  // 2. Sort cards by suit and rank
  const sorted = [...cards].sort((a, b) => {
    const s = (SUIT_ORDER[a.suit] ?? 99) - (SUIT_ORDER[b.suit] ?? 99);
    if (s !== 0) return s;
    return (RANK_ORDER[a.rank] ?? 99) - (RANK_ORDER[b.rank] ?? 99);
  });

  // 3. Bucket into natural groups
  const suitBuckets: Record<string, CardInstance[]> = {};
  for (const c of sorted) {
    const key = c.printedJoker ? 'JOKER' : c.suit;
    if (!suitBuckets[key]) suitBuckets[key] = [];
    suitBuckets[key].push(c);
  }

  const result: ShowdownGroup[] = [];

  for (const [, groupCards] of Object.entries(suitBuckets)) {
    if (groupCards.length > 5) {
      const mid = Math.ceil(groupCards.length / 2);
      const c1 = groupCards.slice(0, mid);
      const c2 = groupCards.slice(mid);
      [c1, c2].forEach((chunk) => {
        const type = evaluateCardGroup(chunk, wildJoker, isRummy21 ? 'RUMMY_21' : 'POINTS_13');
        const pts = isWinner ? 0 : chunk.reduce((sum, c) => sum + getCardScore(c, wildJoker), 0);
        result.push({ type, cards: sortGroupCardsForDisplay(chunk, type, wildJoker), pts });
      });
    } else {
      const type = evaluateCardGroup(groupCards, wildJoker, isRummy21 ? 'RUMMY_21' : 'POINTS_13');
      const pts = isWinner ? 0 : groupCards.reduce((sum, c) => sum + getCardScore(c, wildJoker), 0);
      result.push({ type, cards: sortGroupCardsForDisplay(groupCards, type, wildJoker), pts });
    }
  }

  return applyRummyGroupPenalties(result, wildJoker, isWinner, isRummy21);
}

/**
 * Ensures valid sequences and sets are exempt (0 pts) according to official Indian Rummy rules.
 * Only unmelded/invalid cards show penalty points when sufficient sequences exist.
 */
function applyRummyGroupPenalties(
  groups: ShowdownGroup[],
  wildJoker: CardInstance | null,
  isWinner: boolean,
  isRummy21 = false
): ShowdownGroup[] {
  if (isWinner || !groups || groups.length === 0) {
    return groups.map((g) => ({ ...g, pts: 0 }));
  }

  let pureCount = 0;
  let totalSeqCount = 0;
  for (const g of groups) {
    if (g.type === 'PURE_SEQUENCE') {
      pureCount++;
      totalSeqCount++;
    } else if (g.type === 'IMPURE_SEQUENCE') {
      totalSeqCount++;
    }
  }

  // In 21-Card Rummy, at least 3 pure sequences or tunnelas are required before other valid melds become exempt.
  // In 13-Card Rummy, at least 1 pure sequence + at least 2 total sequences are required.
  const hasMeldExemption = isRummy21 ? pureCount >= 3 : (pureCount >= 1 && totalSeqCount >= 2);

  return groups.map((g) => {
    // 1. If player has met the required pure sequence requirement:
    // All valid sequences and sets are EXEMPT (0 pts); only INVALID groups count!
    if (hasMeldExemption) {
      if (g.type === 'PURE_SEQUENCE' || g.type === 'IMPURE_SEQUENCE' || g.type === 'SET') {
        return { ...g, pts: 0 };
      }
      const rawPts = g.cards.reduce((sum, c) => sum + getCardScore(c, wildJoker), 0);
      return { ...g, pts: rawPts };
    }

    // 2. If player has at least 1 pure sequence:
    // Pure sequences are EXEMPT (0 pts); all other groups (impure, sets, invalid) count!
    if (pureCount >= 1) {
      if (g.type === 'PURE_SEQUENCE') {
        return { ...g, pts: 0 };
      }
      const rawPts = g.cards.reduce((sum, c) => sum + getCardScore(c, wildJoker), 0);
      return { ...g, pts: rawPts };
    }

    // 3. If player has NO pure sequence:
    // ALL groups count their card points (excluding jokers = 0 pts)
    const rawPts = g.cards.reduce((sum, c) => sum + getCardScore(c, wildJoker), 0);
    return { ...g, pts: rawPts };
  });
}

export const GameResultModal: React.FC<GameResultModalProps> = ({ isOpen, onOpenScoreboard }) => {
  const gameState = useGameStore((s) => s.gameState);
  if (!isOpen || !gameState || gameState.gameStatus !== 'COMPLETED') return null;

  const modalKey = `${gameState.tableId ?? ''}-${gameState.gameId ?? ''}-${gameState.dealNumber ?? 1}`;
  return <GameResultView key={modalKey} isOpen={isOpen} onOpenScoreboard={onOpenScoreboard} />;
};

const GameResultView: React.FC<GameResultModalProps> = ({ isOpen, onOpenScoreboard }) => {
  const { containerRef, onWheel, onTouchStart, onTouchMove, onTouchEnd } = useModalScroll();
  const {
    gameState,
    gameSettlement,
    tableId,
    playerId,
    displayName,
    avatarId,
    groups: myVisualGroups,
    lastKnownHand,
    lastGameConfig,
    switchTableSession,
    setWalletBalance,
  } = useGameStore();
  const switchingTableRef = React.useRef<string | null>(null);

  const [trnResult, setTrnResult] = useState<{
    tournamentId: string;
    title: string;
    status: string;
    fixedPrizeRs: number;
    roundNumber: number;
    totalRounds: number;
    isFinalTable?: boolean;
    finishedTables?: number;
    totalTablesInRound?: number;
    roundDone: boolean;
    isTableWinner?: boolean;
    qualified: boolean;
    awaitingNextRoundSchedule?: boolean;
    pendingRoundNumber?: number | null;
    nextRoundScheduledAt?: string | null;
    nextTableId: string | null;
    finalRankings: Array<{ rank: number; playerId: string; displayName: string; prizeRs: number }>;
    myRank: number | null;
    myPrizeRs: number;
  } | null>(null);

  const isScheduledTournament = Boolean(tableId && tableId.startsWith('TBL_TRN_'));
  const isPrivateRoom = Boolean(tableId && tableId.startsWith('TBL_PRV_'));
  const privateRoomCode = isPrivateRoom && tableId ? tableId.slice('TBL_PRV_'.length).split('_')[0] : '';
  const [returningToRoom, setReturningToRoom] = useState(false);
  const [activeTab, setActiveTab] = useState<'cards' | 'scorecard' | 'rankings'>('cards');

  const isCompleted = gameState?.gameStatus === 'COMPLETED';
  const winnerId = gameState?.winnerId;
  const isWinner = winnerId === playerId;

  const activeRulesetId = (gameSettlement?.rulesetId ?? gameState?.rulesetId ?? lastGameConfig?.rulesetId ?? 'POINTS_13').toUpperCase();
  const isPool = Boolean(gameState?.eliminationThreshold || activeRulesetId.includes('POOL'));
  const isDeals = Boolean((gameState?.totalDeals ?? 0) > 1 || activeRulesetId.includes('DEAL'));
  const scheduledDeals = activeRulesetId.includes('3') ? 3 : 2;
  const totalDeals = gameState?.totalDeals ?? scheduledDeals;
  const isTieBreaker = isDeals && (totalDeals > scheduledDeals || (gameState?.dealNumber ?? 1) > scheduledDeals);
  const threshold = gameState?.eliminationThreshold || (activeRulesetId.includes('201') ? 201 : 101);
  const isMultiDealGame = isPool || isDeals;
  const isIntermediateDeal = isMultiDealGame && !gameState?.tournamentWinnerId;
  const isTournamentWinner = (isMultiDealGame || isScheduledTournament) && Boolean(gameState?.tournamentWinnerId);
  const canAutoPlayNext = Boolean(isOpen && isCompleted && !isIntermediateDeal && !isScheduledTournament && !isPrivateRoom);

  const [dealCountdown, setDealCountdown] = useState<number>(gameState?.nextDealCountdown ?? 5);
  const [autoPlayCountdown, setAutoPlayCountdown] = useState<number>(20);
  const [autoPlayPausedReason, setAutoPlayPausedReason] = useState<'cancelled' | 'insufficient-balance' | null>(null);
  const [isStartingNext, setIsStartingNext] = useState(false);
  const autoCancelRef = React.useRef(false);

  const matchKey = gameState
    ? `${gameState.tableId}:${gameState.gameId ?? ''}:d${gameState.dealNumber ?? 1}`
    : '';

  useEffect(() => {
    autoCancelRef.current = false;
    setAutoPlayCountdown(20);
    setAutoPlayPausedReason(null);
    setIsStartingNext(false);
  }, [matchKey, isOpen]);

  useEffect(() => {
    if (!canAutoPlayNext || autoPlayPausedReason !== null || isStartingNext) return;
    if (autoPlayCountdown <= 0) return;
    const timer = window.setTimeout(() => {
      setAutoPlayCountdown((prev) => Math.max(0, prev - 1));
    }, 1000);
    return () => window.clearTimeout(timer);
  }, [canAutoPlayNext, autoPlayCountdown, autoPlayPausedReason, isStartingNext]);

  const effectiveRulesetId = gameState?.rulesetId ?? lastGameConfig?.rulesetId ?? 'POINTS_13';
  const effectiveStakeTier = gameState?.stakeTier ?? gameSettlement?.stakeTier ?? lastGameConfig?.entryFee ?? 8;
  const effectiveMaxPlayers = Math.max(2, lastGameConfig?.maxPlayers ?? 0, (gameState?.opponents?.length ?? 0) + 1);

  const triggerPlayAgain = async (fromAuto: boolean) => {
    if (isStartingNext) return;
    if (fromAuto && autoCancelRef.current) return;
    setIsStartingNext(true);
    const res = await startQuickMatchFromTable({
      mode: 'play-again',
      leaveFirst: true,
      rulesetId: effectiveRulesetId,
      entryFee: effectiveStakeTier,
      maxPlayers: effectiveMaxPlayers,
      waitForSettlement: fromAuto || !gameSettlement,
    });
    if (!res.ok) {
      setIsStartingNext(false);
      if (res.reason === 'insufficient-balance') {
        autoCancelRef.current = true;
        setAutoPlayPausedReason('insufficient-balance');
      } else if (res.reason === 'cancelled') {
        autoCancelRef.current = true;
        setAutoPlayPausedReason('cancelled');
      }
    }
  };

  useEffect(() => {
    if (!canAutoPlayNext || autoPlayPausedReason !== null || isStartingNext) return;
    if (autoPlayCountdown !== 0) return;
    void triggerPlayAgain(true);
    // eslint-disable-next-line react-hooks/exhaustive-deps -- fire once when countdown hits 0
  }, [canAutoPlayNext, autoPlayCountdown, autoPlayPausedReason, isStartingNext]);

  useEffect(() => {
    if (gameState?.nextDealCountdown !== undefined && gameState?.nextDealCountdown !== null) {
      setDealCountdown(gameState.nextDealCountdown);
    }
  }, [gameState?.nextDealCountdown]);

  useEffect(() => {
    if (!isOpen || !isIntermediateDeal) return;
    const interval = setInterval(() => {
      setDealCountdown((prev) => (prev > 0 ? prev - 1 : 0));
    }, 1000);
    return () => clearInterval(interval);
  }, [isOpen, isIntermediateDeal]);

  // Poll tournament status & prize payouts when playing a scheduled tournament table
  useEffect(() => {
    if (!isOpen || !isScheduledTournament || isIntermediateDeal || !tableId || !playerId) return;
    let cancelled = false;

    const pollTournament = async () => {
      try {
        const res = await authFetch(
          `${getApiBaseUrl()}/api/tournaments/by-table/${encodeURIComponent(tableId)}?playerId=${encodeURIComponent(playerId)}`
        );
        if (!res.ok) return;
        const data = await res.json();
        if (cancelled || !data.success) return;
        setTrnResult(data);

        // If player qualified and next round table is ready, auto-seat into next round
        if (data.nextTableId && data.nextTableId !== tableId && switchingTableRef.current !== data.nextTableId) {
          switchingTableRef.current = data.nextTableId;
          soundEngine.play('deal');
          switchTableSession(data.nextTableId);
          socketClient.joinNextTournamentTable();
          return;
        }

        // Refresh wallet balance once tournament completes & prizes are credited
        if (data.status === 'COMPLETED' && Number(data.myPrizeRs ?? 0) > 0) {
          const balRes = await authFetch(`${getApiBaseUrl()}/api/wallet/balance?playerId=${encodeURIComponent(playerId)}`);
          if (balRes.ok) {
            const balData = await balRes.json();
            setWalletBalance(Number(balData.balance ?? 0));
          }
        }
      } catch {
        // silent retry
      }
    };

    pollTournament();
    const onVisible = () => {
      if (!document.hidden) void pollTournament();
    };
    const id = setInterval(() => {
      if (!document.hidden) void pollTournament();
    }, 1000);
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      cancelled = true;
      clearInterval(id);
      document.removeEventListener('visibilitychange', onVisible);
    };
  }, [isOpen, isScheduledTournament, isIntermediateDeal, tableId, playerId, switchTableSession, setWalletBalance]);

  useEffect(() => {
    if (!isOpen || !isCompleted) return;
    if (isTournamentWinner) {
      if (gameState?.tournamentWinnerId === playerId) {
        confetti({
          particleCount: 160,
          spread: 90,
          origin: { y: 0.5 },
        });
        soundEngine.play('win');
      } else {
        soundEngine.play('lose');
      }
    } else if (isWinner) {
      confetti({
        particleCount: 130,
        spread: 75,
        origin: { y: 0.5 },
      });
      soundEngine.play('win');
    } else {
      soundEngine.play('lose');
    }
  }, [isOpen, isCompleted, isWinner, isTournamentWinner, gameState?.tournamentWinnerId, playerId]);

  if (!isOpen || !isCompleted || !gameState) return null;

  const opponents = gameState.opponents ?? [];
  const winnerName = isWinner
    ? (displayName || 'You')
    : opponents.find((p) => p.playerId === winnerId)?.displayName ?? 'Opponent';

  const myScore = isWinner ? 0 : (gameState.viewerScore ?? (opponents.length > 0 ? opponents[0].score : 80));
  const myStatus = isWinner ? 'WON' : (gameState.viewerStatus ?? 'LOST');

  // Viewer's cards
  const myShowdownCards: CardInstance[] =
    gameState.hand && gameState.hand.length > 0
      ? gameState.hand
      : lastKnownHand && lastKnownHand.length > 0
        ? lastKnownHand
        : myVisualGroups && myVisualGroups.length > 0
          ? myVisualGroups.flatMap((g) => g.cards)
          : [];

  // Winner's cards
  const winnerOpponent = opponents.find((p) => p.playerId === winnerId);
  const rawWinnerCards: CardInstance[] = isWinner
    ? myShowdownCards
    : winnerOpponent?.hand && winnerOpponent.hand.length > 0
      ? winnerOpponent.hand
      : gameState.winningGroups && gameState.winningGroups.length > 0
        ? gameState.winningGroups.flatMap((wg) => wg.cards)
        : [];

  const viewerCum = gameState.viewerCumulativeScore ?? (isWinner ? 0 : myScore);
  const viewerChips = gameState.viewerChipBalance ?? 0;
  const viewerEliminated = Boolean(
    gameState.viewerIsEliminated ||
    gameState.viewerStatus === 'ELIMINATED' ||
    (isPool && viewerCum >= threshold)
  );

  const unrankedPlayers = [
    {
      playerId,
      name: displayName || 'You',
      isMe: true,
      isWinner,
      status: myStatus,
      score: myScore,
      cumulativeScore: viewerCum,
      chipBalance: viewerChips,
      isEliminated: viewerEliminated,
      wrongShow: Boolean(gameState.viewerWrongShow),
      hand: isWinner && rawWinnerCards.length > 0 ? rawWinnerCards : myShowdownCards,
      isBot: false,
      avatarPhoto: photoForCharacter(avatarId),
    },
    ...opponents.map((opp) => {
      const isThisOpponentWinner = opp.playerId === winnerId;
      const oppHand = isThisOpponentWinner && rawWinnerCards.length > 0
        ? rawWinnerCards
        : (opp.hand || []);
      const oppCum = opp.cumulativeScore ?? opp.score ?? 0;
      const oppStanding = gameState.standings?.find((s) => s.playerId === opp.playerId);
      const oppChips = opp.chipBalance ?? oppStanding?.chipBalance ?? 0;
      const oppElim = Boolean(
        opp.isEliminated ||
        opp.status === 'ELIMINATED' ||
        (isPool && oppCum >= threshold)
      );
      const av = getAvatarForPlayer(opp.displayName || opp.playerId);
      const avPhoto = opp.avatarId ? photoForCharacter(opp.avatarId) : av.photo;
      return {
        playerId: opp.playerId,
        name: opp.displayName,
        isMe: false,
        isWinner: isThisOpponentWinner,
        status: isThisOpponentWinner ? 'WON' : opp.status,
        score: opp.score,
        cumulativeScore: oppCum,
        chipBalance: oppChips,
        isEliminated: oppElim,
        wrongShow: Boolean(opp.wrongShow),
        hand: oppHand,
        isBot: opp.isBot,
        avatarPhoto: avPhoto,
      };
    }),
  ];

  // Winner always first, in Deals highest chip balance first, in pool active lowest cumulative score first
  const matchWinnerId = isTournamentWinner ? (gameState.tournamentWinnerId || winnerId) : winnerId;
  const allPlayers = [...unrankedPlayers].sort((a, b) => {
    if (matchWinnerId) {
      if (a.playerId === matchWinnerId) return -1;
      if (b.playerId === matchWinnerId) return 1;
    }
    if (isDeals) {
      return (b.chipBalance ?? 0) - (a.chipBalance ?? 0) || (a.cumulativeScore ?? 0) - (b.cumulativeScore ?? 0);
    }
    if (isPool) {
      if (a.isEliminated && !b.isEliminated) return 1;
      if (!a.isEliminated && b.isEliminated) return -1;
      return a.cumulativeScore - b.cumulativeScore;
    }
    return a.score - b.score;
  });

  const history = gameState.dealHistory ?? [];
  const maxRecordedDeals = Math.max(
    history.length,
    isDeals ? totalDeals : 1,
    gameState.dealNumber ?? 1
  );

  const getPlayerDealScore = (pId: string, dNum: number, pScore: number, pIsWinner: boolean): number | null => {
    const rec = history.find((h) => h.dealNumber === dNum);
    if (rec && rec.roundScores && rec.roundScores[pId] !== undefined) {
      return rec.roundScores[pId];
    }
    // If this deal is the current deal and record isn't in history yet
    if (dNum === (gameState.dealNumber ?? 1)) {
      return pIsWinner ? 0 : pScore;
    }
    return null;
  };

  const isRummy21 = activeRulesetId.includes('21') || activeRulesetId === 'RUMMY_21';
  const isPoints13 = activeRulesetId.includes('POINT') || activeRulesetId === 'POINTS_13';
  const isPointsBased = isPoints13 || isRummy21;
  const maxPenaltyCap = isRummy21 ? 120 : 80;

  const variantDisplayName = isRummy21
    ? '21-Card Marriage Rummy'
    : isPoints13
      ? 'Points Rummy (13-Card)'
      : activeRulesetId.includes('POOL')
        ? (activeRulesetId.includes('201') ? 'Pool 201 Rummy' : 'Pool 101 Rummy')
        : `${totalDeals} Deals Rummy`;

  const stakeTier = gameState?.stakeTier ?? gameSettlement?.stakeTier ?? lastGameConfig?.entryFee ?? 8;
  let displayGrossPot = gameSettlement?.totalGrossPot ?? 0;
  let displayRake = gameSettlement?.platformRakeAmount ?? 0;
  let displayPrize = gameSettlement?.netWinnerPrize ?? 0;

  if (!gameSettlement) {
    if (isPointsBased) {
      const ptValue = stakeTier / maxPenaltyCap;
      let calculatedPot = 0;
      unrankedPlayers.forEach((p) => {
        if (!p.isWinner) {
          const penalty = Math.min(maxPenaltyCap, Math.max(0, p.score));
          calculatedPot += Math.min(stakeTier, penalty * ptValue);
        }
      });
      displayGrossPot = calculatedPot;
      displayRake = calculatedPot * 0.15;
      displayPrize = calculatedPot - displayRake;
    } else if (gameState.prizePool != null) {
      displayPrize = gameState.prizePool;
      displayGrossPot = Math.round((gameState.prizePool / 0.85) * 100) / 100;
      displayRake = displayGrossPot - displayPrize;
    } else {
      displayGrossPot = stakeTier * unrankedPlayers.length;
      displayRake = displayGrossPot * 0.15;
      displayPrize = displayGrossPot - displayRake;
    }
  }

  const split = isPool && isIntermediateDeal ? gameState.split ?? null : null;
  const splitPayouts = gameSettlement?.splitPayouts ?? null;
  const nameOf = (id: string) =>
    id === playerId ? 'You' : unrankedPlayers.find((p) => p.playerId === id)?.name ?? id;
  const rejoinFee = gameState.rejoinFee || stakeTier;

  const handleRematch = () => {
    autoCancelRef.current = true;
    setAutoPlayPausedReason('cancelled');
    void triggerPlayAgain(false);
  };

  const handleLeave = () => {
    autoCancelRef.current = true;
    setAutoPlayPausedReason('cancelled');
    cancelQuickMatch();
    soundEngine.play('click');
    void socketClient.leaveTableAndDisconnect();
  };

  const handleLeavePrivateRoom = async () => {
    if (returningToRoom) return;
    setReturningToRoom(true);
    soundEngine.play('click');
    if (privateRoomCode && playerId) {
      try {
        await authFetch(`${getApiBaseUrl()}/api/rooms/${encodeURIComponent(privateRoomCode)}/leave`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ playerId, close: false }),
        });
      } catch {
        // Ignore network errors when leaving finished table
      }
    }
    await socketClient.leaveTableAndDisconnect();
  };

  const handleReturnToRoomLobby = async () => {
    if (!privateRoomCode || returningToRoom) return;
    setReturningToRoom(true);
    soundEngine.play('click');
    try {
      await authFetch(`${getApiBaseUrl()}/api/rooms/${encodeURIComponent(privateRoomCode)}/return`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ playerId }),
      });
    } catch {
      // PrivateRoomLobby will retry /return upon mount
    }
    try {
      sessionStorage.setItem('rummy_open_private_tab', '1');
      sessionStorage.setItem('rummy_open_private_room', privateRoomCode);
    } catch { /* ignore */ }
    await socketClient.leaveTableAndDisconnect();
  };

  const computePlayerSettlement = (p: (typeof allPlayers)[number]) => {
    const playerDetail = gameSettlement?.playerDetails?.[p.playerId];
    const isSettledWinner = playerDetail
      ? playerDetail.isWinner
      : (isTournamentWinner ? p.playerId === matchWinnerId : p.isWinner);
    let pLoss = playerDetail?.lossAmount;
    let pRefund = playerDetail?.refundAmount;

    if (pLoss === undefined) {
      if (isSettledWinner) {
        pLoss = 0;
        pRefund = 0;
      } else if (isPointsBased) {
        const ptVal = stakeTier / maxPenaltyCap;
        const penalty = p.score > 0
          ? Math.min(maxPenaltyCap, p.score)
          : (p.wrongShow ? maxPenaltyCap : p.status === 'DROPPED' ? (isRummy21 ? 30 : 20) : maxPenaltyCap);
        pLoss = Math.min(stakeTier, penalty * ptVal);
        pRefund = Math.max(0, stakeTier - pLoss);
      } else {
        pLoss = isIntermediateDeal ? 0 : stakeTier;
        pRefund = 0;
      }
    }

    const netRs = playerDetail?.netWalletDelta != null
      ? Number(playerDetail.netWalletDelta)
      : splitPayouts?.[p.playerId] != null
        ? Number(splitPayouts[p.playerId]) - Number(stakeTier)
        : isSettledWinner
          ? (isPointsBased ? Number(displayPrize) : Number(displayPrize) - Number(stakeTier))
          : -Number(pLoss ?? 0);

    const totalCredit = splitPayouts?.[p.playerId] != null
      ? Number(splitPayouts[p.playerId])
      : isSettledWinner
        ? (isPointsBased
            ? Number(playerDetail?.initialStake ?? stakeTier) + Number(playerDetail?.winAmount ?? displayPrize)
            : Number(playerDetail?.winAmount ?? displayPrize))
        : Number(pRefund ?? 0);

    return { pLoss: Number(pLoss ?? 0), pRefund, netRs, totalCredit, isSettledWinner };
  };

  const viewerPlayer = allPlayers.find((p) => p.isMe) ?? allPlayers[0];
  const viewerSettlement = viewerPlayer ? computePlayerSettlement(viewerPlayer) : null;
  const isFreePrivateRoom = isPrivateRoom && stakeTier === 0 && displayGrossPot === 0;

  const dealNum = gameState.dealNumber ?? 1;
  const windowTitle = isScheduledTournament
    ? 'SCORE WINDOW · TOURNAMENT'
    : isPrivateRoom
      ? 'SCORE WINDOW · PRIVATE ROOM'
      : isIntermediateDeal
        ? (isTieBreaker ? `SCORE WINDOW · PLAYOFF DEAL ${dealNum}` : `SCORE WINDOW · DEAL ${dealNum}`)
        : isTournamentWinner
          ? (isDeals ? (isTieBreaker ? 'SCORE WINDOW · PLAYOFF FINAL' : 'SCORE WINDOW · DEALS FINAL') : 'SCORE WINDOW · POOL FINAL')
          : 'SCORE WINDOW';

  const modeBadgeLabel = isScheduledTournament
    ? `${(trnResult?.title || variantDisplayName).toUpperCase()} · ${trnResult?.status === 'COMPLETED' ? 'FINAL' : `R${trnResult?.roundNumber ?? 1}`}`
    : isPrivateRoom
      ? `ROOM #${privateRoomCode || 'PRV'} · ${variantDisplayName.toUpperCase()}`
      : isDeals && isIntermediateDeal
        ? `DEAL ${dealNum}/${totalDeals} · ${variantDisplayName.toUpperCase()}`
        : variantDisplayName.toUpperCase();

  const isRoundTableWin = Boolean(gameState.tournamentWinnerId === playerId || trnResult?.isTableWinner);
  const isRoundAdvancing = Boolean(isRoundTableWin || trnResult?.qualified);
  const isRoundSettled = Boolean(trnResult?.roundDone || trnResult?.awaitingNextRoundSchedule);
  const isRoundEliminated = Boolean(isRoundSettled && !trnResult?.qualified);
  const pendingRoundNum = trnResult?.pendingRoundNumber ?? ((trnResult?.roundNumber ?? 1) + 1);
  const scheduledRoundTime = (() => {
    if (!trnResult?.nextRoundScheduledAt) return '';
    const d = new Date(trnResult.nextRoundScheduledAt);
    if (Number.isNaN(d.getTime())) return '';
    return d.toLocaleString('en-IN', { day: 'numeric', month: 'short', hour: 'numeric', minute: '2-digit' });
  })();

  const heroPositive = Boolean(
    (isScheduledTournament && trnResult && !trnResult.isFinalTable && trnResult.status !== 'COMPLETED' && isRoundAdvancing && !isRoundEliminated) ||
    (isScheduledTournament && trnResult?.status === 'COMPLETED' && (trnResult.myPrizeRs ?? 0) > 0) ||
    (isTournamentWinner && !isScheduledTournament && gameState.tournamentWinnerId === playerId) ||
    (!isTournamentWinner && isWinner)
  );

  const allRoundTablesDone = Boolean(
    trnResult && (trnResult.finishedTables ?? 0) >= Math.max(1, trnResult.totalTablesInRound ?? 1)
  );
  const nextRoundNum = (trnResult?.roundNumber ?? 1) + 1;

  const trnStatusBannerText = isScheduledTournament
    ? isTournamentWinner && trnResult && !trnResult.isFinalTable && trnResult.status !== 'COMPLETED'
      ? (trnResult.nextTableId
        ? `Qualified! Joining Round ${nextRoundNum} table automatically…`
        : isRoundEliminated
          ? 'You lose — better luck next tournament. Eliminated from next round.'
          : isRoundAdvancing
            ? (scheduledRoundTime
              ? `Qualified for Round ${pendingRoundNum} (Scheduled ${scheduledRoundTime})`
              : (isRoundSettled || allRoundTablesDone)
                ? `Qualified for Round ${pendingRoundNum} · Awaiting Admin schedule`
                : `Qualified for Next Round · Waiting other tables (${trnResult.finishedTables ?? 1}/${trnResult.totalTablesInRound ?? 1})`)
            : (allRoundTablesDone
              ? `All tables finished · Checking Round ${trnResult.roundNumber} qualifiers…`
              : `Table finished · Checking qualifiers (${trnResult.finishedTables ?? 1}/${trnResult.totalTablesInRound ?? 1})…`))
      : trnResult?.status === 'COMPLETED'
        ? ((trnResult.myPrizeRs ?? 0) > 0
          ? `Tournament Champion! +₹ ${formatAmount(Number(trnResult.myPrizeRs))} credited to your wallet!`
          : `Finished Rank #${trnResult.myRank ?? '-'} in ${trnResult.title}`)
        : null
    : null;

  const hasTournamentRankings = Boolean(
    isScheduledTournament && trnResult?.status === 'COMPLETED' && trnResult.finalRankings.length > 0
  );
  const viewerNetAmount = viewerSettlement?.netRs ?? 0;
  const effectiveTab =
    activeTab === 'scorecard' && !isMultiDealGame
      ? 'cards'
      : activeTab === 'rankings' && !hasTournamentRankings
        ? 'cards'
        : activeTab;

  return (
    <div
      ref={containerRef}
      className="result-page-screen"
      role="dialog"
      aria-modal="true"
      aria-label="Game Score Window"
      onWheel={onWheel}
      onTouchStart={onTouchStart}
      onTouchMove={onTouchMove}
      onTouchEnd={onTouchEnd}
    >
      <div className="res-panel jw-panel">
        <div className="jw-window">
          {/* Header Bar — Clean Crimson & Gold Royal Header matching Junglee Score Window layout */}
          <header className="jw-header">
            <div className="jw-header-spacer" aria-hidden="true" />

            <div className="jw-header-center">
              <h2 className="jw-title">{windowTitle}</h2>
              <span className="jw-mode-sub">
                {modeBadgeLabel}
                {gameState.tableId && !isPrivateRoom && !isScheduledTournament ? ` · #${shortTableRef(gameState.tableId)}` : ''}
              </span>
            </div>

            <div className="jw-header-right">
              <SoundToggle compact />
              <FullscreenToggle compact />
            </div>
          </header>

          {/* Compact Contextual Alerts / Multi-Deal / Tournament Strip */}
          {(isMultiDealGame || hasTournamentRankings || trnStatusBannerText || (isPool && viewerEliminated) || split || splitPayouts || isTournamentWinner) && (
            <div className="jw-alerts-stack">
              {isTournamentWinner && !isScheduledTournament && (
                <div className={`res-notice res-notice--row ${heroPositive ? 'res-notice--success' : 'res-notice--info'}`}>
                  <div className="jw-alert-inline">
                    <Trophy size={15} color="#fbbf24" />
                    <div>
                      <div className="res-notice-head">
                        {gameState.tournamentWinnerId === playerId
                          ? (isDeals ? (isTieBreaker ? 'Playoff Champion!' : 'Deals Match Champion!') : 'Pool Champion!')
                          : `${winnerName} Won the ${isDeals ? (isTieBreaker ? 'Playoff' : 'Deals Match') : 'Pool Tournament'}`}
                      </div>
                      <div className="res-notice-sub">
                        {!isFreePrivateRoom && `Winner Payout: ₹ ${formatAmount(Number(displayPrize))}`}
                        {viewerNetAmount !== 0 && !isFreePrivateRoom && ` · Your Net: ${viewerNetAmount > 0 ? `+₹ ${formatAmount(viewerNetAmount)}` : `-₹ ${formatAmount(Math.abs(viewerNetAmount))}`}`}
                      </div>
                    </div>
                  </div>
                </div>
              )}

              {trnStatusBannerText && (
                <div className={`res-notice res-notice--row ${isRoundEliminated ? 'res-notice--danger' : heroPositive ? 'res-notice--success' : 'res-notice--info'}`}>
                  <div className="jw-alert-inline">
                    <Trophy size={15} color={isRoundEliminated ? '#fda4af' : '#fbbf24'} />
                    <span className="res-notice-head">{trnStatusBannerText}</span>
                  </div>
                </div>
              )}

              {isPool && viewerEliminated && (
                <div className="res-notice res-notice--row res-notice--danger">
                  <div className="jw-alert-inline">
                    <AlertCircle size={15} color={gameState?.canRejoin ? '#6ee7b7' : '#fda4af'} />
                    <div>
                      <div className="res-notice-head">Eliminated ({viewerCum}/{threshold} pts)</div>
                      <div className="res-notice-sub">
                        {gameState?.canRejoin
                          ? `Eligible to Re-Join at ${gameState.rejoinScore} pts!`
                          : 'Re-Join is not available right now.'}
                      </div>
                    </div>
                  </div>
                  {gameState?.canRejoin && (
                    <button
                      type="button"
                      className="res-inline-btn res-inline-btn--accept"
                      onClick={() => {
                        soundEngine.play('click');
                        socketClient.rejoinTable();
                      }}
                    >
                      Re-Join (₹{rejoinFee})
                    </button>
                  )}
                </div>
              )}

              {split && (
                <div className="res-notice res-notice--info">
                  <div className="jw-split-row">
                    <div className="res-notice-head">
                      {split.requestedBy
                        ? `${nameOf(split.requestedBy)} asked to split the prize`
                        : 'Split the prize and end the game?'}
                    </div>
                    <div className="res-notice-actions">
                      {split.canRequest && (
                        <button
                          type="button"
                          className="res-inline-btn"
                          onClick={() => {
                            soundEngine.play('click');
                            socketClient.requestSplit();
                          }}
                        >
                          Request Split
                        </button>
                      )}
                      {split.awaitingMyAnswer && (
                        <>
                          <button
                            type="button"
                            className="res-inline-btn res-inline-btn--accept"
                            onClick={() => {
                              soundEngine.play('click');
                              socketClient.respondSplit(true);
                            }}
                          >
                            Accept
                          </button>
                          <button
                            type="button"
                            className="res-inline-btn res-inline-btn--decline"
                            onClick={() => {
                              soundEngine.play('click');
                              socketClient.respondSplit(false);
                            }}
                          >
                            Decline
                          </button>
                        </>
                      )}
                      {split.requestedBy && !split.awaitingMyAnswer && (
                        <span className="res-notice-sub">Waiting for other players…</span>
                      )}
                    </div>
                  </div>
                  <div className="res-split-grid">
                    {Object.entries(split.payouts).map(([pid, amount]) => (
                      <React.Fragment key={pid}>
                        <span>{nameOf(pid)}</span>
                        <strong className="his-tx-amount--credit">₹ {formatAmount(Number(amount))}</strong>
                        <span className="res-notice-sub">
                          {split.requestedBy ? (split.acceptedBy.includes(pid) ? '✓ Accepted' : 'Waiting…') : ''}
                        </span>
                      </React.Fragment>
                    ))}
                  </div>
                </div>
              )}

              {splitPayouts && (
                <div className="res-notice res-notice--success">
                  <div className="res-notice-head">
                    {isDeals ? 'Tie-breakers level: prize shared' : 'Prize split agreed'}
                  </div>
                  <div className="res-split-grid res-split-grid--done">
                    {Object.entries(splitPayouts).map(([pid, amount]) => (
                      <React.Fragment key={pid}>
                        <span>{nameOf(pid)}</span>
                        <strong className="his-tx-amount--credit">+₹ {formatAmount(Number(amount))}</strong>
                      </React.Fragment>
                    ))}
                  </div>
                </div>
              )}

              {(isMultiDealGame || hasTournamentRankings) && (
                <div className="jw-tabs-bar">
                  <div className="jw-tabs-group">
                    <button
                      type="button"
                      className={`jw-tab-btn${effectiveTab === 'cards' ? ' is-active' : ''}`}
                      onClick={() => {
                        soundEngine.play('click');
                        setActiveTab('cards');
                      }}
                    >
                      Showdown Cards
                    </button>
                    {isMultiDealGame && (
                      <button
                        type="button"
                        className={`jw-tab-btn${effectiveTab === 'scorecard' ? ' is-active' : ''}`}
                        onClick={() => {
                          soundEngine.play('click');
                          setActiveTab('scorecard');
                        }}
                      >
                        {isDeals ? `${totalDeals}-Deals Scorecard` : `Pool ${threshold} Rounds`}
                      </button>
                    )}
                    {hasTournamentRankings && (
                      <button
                        type="button"
                        className={`jw-tab-btn${effectiveTab === 'rankings' ? ' is-active' : ''}`}
                        onClick={() => {
                          soundEngine.play('click');
                          setActiveTab('rankings');
                        }}
                      >
                        Final Standings
                      </button>
                    )}
                  </div>
                  {isMultiDealGame && (
                    <span className="jw-tab-meta">
                      {isDeals
                        ? (isTieBreaker ? `Playoff Deal ${dealNum}` : `Deal ${dealNum} of ${totalDeals}`)
                        : `Limit: ${threshold} pts · Pool Pot: ₹${formatAmount(Number(displayPrize))}`}
                    </span>
                  )}
                </div>
              )}
            </div>
          )}

          {/* Body */}
          <main className="jw-body">
            {effectiveTab === 'rankings' && trnResult ? (
              <div className="jw-subview-pad">
                <div className="res-table-subhead">
                  <span>Final Tournament Payouts ({trnResult.title})</span>
                  <span>Fixed Prize: ₹ {formatAmount(Number(trnResult.fixedPrizeRs ?? 0))}</span>
                </div>
                <div className="his-list">
                  {trnResult.finalRankings.map((fr) => {
                    const isChamp = fr.prizeRs > 0;
                    const isMe = fr.playerId === playerId;
                    return (
                      <div key={fr.rank} className={`his-row${isChamp ? ' res-row--winner' : ''}`}>
                        <div className="res-row-player">
                          <span className={`res-rank-pill${fr.rank === 1 || isChamp ? ' res-rank-pill--winner' : ''}`}>
                            #{fr.rank}
                          </span>
                          <div className="his-row-main">
                            <div className="his-row-title-line">
                              <span className="his-row-variant">{fr.displayName || fr.playerId}</span>
                              {isMe && <span className="his-row-tag">YOU</span>}
                            </div>
                            <div className="his-row-date">Rank #{fr.rank}</div>
                          </div>
                        </div>
                        <div className="his-row-meta">
                          <span className={isChamp ? 'his-tx-amount his-tx-amount--credit' : 'his-row-score'}>
                            {isChamp ? `+₹ ${formatAmount(Number(fr.prizeRs))}` : '₹ 0'}
                          </span>
                          <span className={`his-badge ${isChamp ? 'his-badge--won' : 'his-badge--neutral'}`}>
                            {isChamp ? 'Tournament Winner' : 'Runner-up'}
                          </span>
                        </div>
                      </div>
                    );
                  })}
                </div>
              </div>
            ) : effectiveTab === 'scorecard' && isMultiDealGame ? (
              <div className="res-ledger-scroll jw-subview-pad">
                <table className="royal-scoreboard-table res-ledger-table">
                  <thead>
                    <tr>
                      <th style={{ textAlign: 'left', minWidth: '130px' }}>Player</th>
                      {Array.from({ length: maxRecordedDeals }).map((_, idx) => (
                        <th key={idx} style={{ textAlign: 'center', minWidth: '62px' }}>
                          {isDeals && idx + 1 > scheduledDeals ? (
                            <span className="res-sub-gold">Playoff {idx + 1}</span>
                          ) : (
                            `Deal ${idx + 1}`
                          )}
                        </th>
                      ))}
                      <th style={{ textAlign: 'center', minWidth: '96px' }}>
                        {isDeals ? 'Chips' : 'Total Pts'}
                      </th>
                      {!isIntermediateDeal && !isScheduledTournament && (
                        <th style={{ textAlign: 'center', minWidth: '90px' }}>Net Payout</th>
                      )}
                      <th style={{ textAlign: 'right', minWidth: '80px' }}>Status</th>
                    </tr>
                  </thead>
                  <tbody>
                    {allPlayers.map((p, rankIdx) => {
                      const isTournamentChamp =
                        Boolean(gameState.tournamentWinnerId && gameState.tournamentWinnerId === p.playerId) ||
                        (!gameState.tournamentWinnerId && p.isWinner);
                      const isDanger = isPool && !p.isEliminated && (p.cumulativeScore ?? 0) >= threshold * 0.75;
                      const percent = isPool ? Math.min(100, Math.round(((p.cumulativeScore ?? 0) / threshold) * 100)) : 0;

                      let scoreColor = '#6ee7b7';
                      if (p.isEliminated || isDanger) scoreColor = '#fda4af';
                      else if ((p.cumulativeScore ?? 0) >= threshold * 0.5) scoreColor = '#f6dc8a';

                      const rowClass = `${p.isMe ? 'royal-scoreboard-row--viewer' : ''} ${p.isEliminated ? 'royal-scoreboard-row--eliminated' : ''}`;

                      return (
                        <tr key={p.playerId} className={rowClass}>
                          <td>
                            <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
                              <div className="jw-mini-avatar">
                                {p.avatarPhoto ? (
                                  <img src={p.avatarPhoto} alt="" />
                                ) : (
                                  <span>#</span>
                                )}
                              </div>
                              <div style={{ textAlign: 'left' }}>
                                <div className="his-row-variant" style={{ color: p.isMe ? '#f6dc8a' : '#fff8ea', fontSize: '12px' }}>
                                  {p.name}
                                  {p.isMe && <span className="his-row-tag" style={{ marginLeft: '5px' }}>ME</span>}
                                </div>
                                <div className="his-row-date">
                                  {isTournamentChamp && <span className="res-sub-gold" style={{ marginRight: '5px' }}>Champion</span>}
                                  {!isDeals && isDanger && <span className="his-tx-amount--debit" style={{ marginRight: '5px' }}>Danger</span>}
                                  {p.isBot && <span>AI</span>}
                                </div>
                              </div>
                            </div>
                          </td>

                          {Array.from({ length: maxRecordedDeals }).map((_, dIdx) => {
                            const dNum = dIdx + 1;
                            const pts = getPlayerDealScore(p.playerId, dNum, p.score, p.isWinner);
                            return (
                              <td key={dIdx} style={{ textAlign: 'center' }}>
                                {pts === 0 ? (
                                  <span className="royal-score-pill royal-score-pill--win">0 pts</span>
                                ) : pts !== null ? (
                                  <span className="royal-score-pill royal-score-pill--penalty">+{pts}</span>
                                ) : (
                                  <span style={{ color: 'rgba(231, 222, 203, 0.45)' }}>—</span>
                                )}
                              </td>
                            );
                          })}

                          <td style={{ textAlign: 'center' }}>
                            {isDeals ? (
                              <span className="res-sub-gold" style={{ fontSize: '12.5px', fontWeight: 800 }}>
                                {p.chipBalance ?? 0}
                              </span>
                            ) : (
                              <>
                                <div style={{ fontWeight: 800, fontSize: '12px', color: scoreColor }}>
                                  {p.cumulativeScore ?? 0}{' '}
                                  <span style={{ fontSize: '10px', color: 'rgba(231, 222, 203, 0.55)' }}>/ {threshold}</span>
                                </div>
                                <div className="royal-score-bar-bg">
                                  <div
                                    className={`royal-score-bar-fill ${isDanger || p.isEliminated ? 'royal-score-bar-fill--danger' : ''}`}
                                    style={{ width: `${percent}%` }}
                                  />
                                </div>
                              </>
                            )}
                          </td>

                          {!isIntermediateDeal && !isScheduledTournament && (() => {
                            const tblSettlement = computePlayerSettlement(p);
                            const netVal = tblSettlement.netRs;
                            return (
                              <td style={{ textAlign: 'center' }}>
                                {isFreePrivateRoom ? (
                                  <span className="his-row-score">Free</span>
                                ) : netVal > 0 ? (
                                  <span className="his-tx-amount his-tx-amount--credit">+₹ {formatAmount(netVal)}</span>
                                ) : netVal < 0 ? (
                                  <span className="his-tx-amount his-tx-amount--debit">-₹ {formatAmount(Math.abs(netVal))}</span>
                                ) : (
                                  <span className="his-row-score">₹ 0</span>
                                )}
                              </td>
                            );
                          })()}

                          <td style={{ textAlign: 'right' }}>
                            {isTournamentChamp ? (
                              <span className="his-badge his-badge--won">{isDeals ? 'Champion' : 'Winner'}</span>
                            ) : p.isEliminated ? (
                              <span className="his-badge his-badge--lost">Eliminated</span>
                            ) : (
                              <span className="his-row-date">Rank #{rankIdx + 1}</span>
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            ) : (
              /* Core Junglee-Style Scoreboard Grid: Player | Result | Cards | Score | Won */
              <div className="jw-table-wrap">
                <div className="jw-grid jw-table-head">
                  <div className="jw-th jw-th-player">Player</div>
                  <div className="jw-th jw-th-result">Result</div>
                  <div className="jw-th jw-th-cards">Cards</div>
                  <div className="jw-th jw-th-score">Score</div>
                  <div className="jw-th jw-th-won">
                    {isIntermediateDeal
                      ? (isDeals ? 'Chips' : 'Total')
                      : isScheduledTournament
                        ? 'Standing'
                        : 'Won'}
                  </div>
                </div>

                <div className="jw-table-body">
                  {allPlayers.map((p, pRankIdx) => {
                    const won = p.isWinner;
                    const isChampion = isTournamentWinner && p.playerId === matchWinnerId;
                    const isRowHighlighted = isChampion || (!isTournamentWinner && won);

                    let playerGroups: ShowdownGroup[] = [];
                    const submittedMeld = gameState.submittedMelds?.[p.playerId];

                    if (won) {
                      playerGroups = autoGroupShowdownCards(
                        p.hand,
                        gameState.cutJoker,
                        true,
                        gameState.winningGroups,
                        isRummy21
                      );
                    } else if (submittedMeld && submittedMeld.length > 0) {
                      const mapped = submittedMeld.map((g) => {
                        const groupType = evaluateCardGroup(g.cards, gameState.cutJoker, gameState.rulesetId);
                        return {
                          type: groupType,
                          cards: sortGroupCardsForDisplay(g.cards, groupType, gameState.cutJoker),
                          pts: 0,
                        };
                      });
                      playerGroups = applyRummyGroupPenalties(mapped, gameState.cutJoker, false, isRummy21);
                    } else if (
                      p.isMe &&
                      myVisualGroups &&
                      myVisualGroups.length > 0 &&
                      myVisualGroups.some((g) => g.cards.length > 0)
                    ) {
                      const mapped = myVisualGroups.map((g) => ({
                        type: g.groupType,
                        cards: sortGroupCardsForDisplay(g.cards, g.groupType, gameState.cutJoker),
                        pts: 0,
                      }));
                      playerGroups = applyRummyGroupPenalties(mapped, gameState.cutJoker, false, isRummy21);
                    } else {
                      playerGroups = autoGroupShowdownCards(
                        p.hand,
                        gameState.cutJoker,
                        false,
                        undefined,
                        isRummy21
                      );
                    }

                    const { pLoss, pRefund, netRs, totalCredit, isSettledWinner } = computePlayerSettlement(p);

                    const rowNetText = isIntermediateDeal
                      ? (isDeals
                        ? (won ? 'Won Deal' : `-${p.score} ch`)
                        : (p.isEliminated ? 'OUT' : won ? '0 pts' : `+${p.score} pts`))
                      : isScheduledTournament
                        ? (isDeals ? (won ? 'Won Table' : `-${p.score} ch`) : won ? '0 pts' : `+${p.score} pts`)
                        : isFreePrivateRoom
                          ? (isChampion || won ? 'Won' : 'Free')
                          : netRs > 0
                            ? `+₹${formatAmount(netRs)}`
                            : netRs < 0
                              ? `-₹${formatAmount(Math.abs(netRs))}`
                              : pLoss > 0
                                ? `-₹${formatAmount(pLoss)}`
                                : '₹0';

                    const isPositiveOutcome = isIntermediateDeal
                      ? won
                      : isScheduledTournament
                        ? won
                        : isFreePrivateRoom
                          ? (isChampion || won)
                          : netRs > 0;

                    const isNegativeOutcome = isIntermediateDeal
                      ? !won
                      : isScheduledTournament
                        ? !won
                        : !isFreePrivateRoom && netRs < 0;

                    const rowNetClass = isPositiveOutcome
                      ? 'jw-won-value jw-won-value--win'
                      : isNegativeOutcome
                        ? 'jw-won-value jw-won-value--loss'
                        : 'jw-won-value';

                    return (
                      <div
                        key={p.playerId}
                        className={[
                          'jw-grid',
                          'jw-row',
                          isRowHighlighted ? 'jw-row--winner' : '',
                          p.isMe && !isRowHighlighted ? 'jw-row--me' : '',
                          p.isEliminated ? 'jw-row--eliminated' : '',
                        ].filter(Boolean).join(' ')}
                      >
                        {/* Col 1: Player Avatar + ME Tag + Name */}
                        <div className="jw-cell jw-cell-player">
                          <div className="jw-avatar-card">
                            {p.isMe && <span className="jw-me-tag">ME</span>}
                            <div className="jw-avatar-media">
                              {p.avatarPhoto ? (
                                <img src={p.avatarPhoto} alt={p.name} />
                              ) : (
                                <span className="jw-avatar-fallback">{p.name.charAt(0).toUpperCase()}</span>
                              )}
                            </div>
                            <span className="jw-avatar-name" title={p.name}>{p.name}</span>
                          </div>
                        </div>

                        {/* Col 2: Result */}
                        <div className="jw-cell jw-cell-result">
                          {isChampion || won ? (
                            <WinnerWreathBadge
                              badgeRank={String(pRankIdx + 1)}
                              label={isChampion && (isPool || isDeals) ? 'CHAMP' : 'WINS'}
                            />
                          ) : p.isEliminated ? (
                            <span className="jw-status jw-status--danger">OUT</span>
                          ) : p.wrongShow ? (
                            <span className="jw-status jw-status--wrong-show">WRONG SHOW</span>
                          ) : p.status === 'DROPPED' ? (
                            <span className="jw-status jw-status--dropped">DROPPED</span>
                          ) : (
                            <span className="jw-status jw-status--lost">LOST</span>
                          )}
                        </div>

                        {/* Col 3: Meld Cards with Crisp Green/Amber/Red Underline Bars */}
                        <div className="jw-cell jw-cell-cards">
                          <div className={`result-row-cards-tray jw-cards-tray${isRummy21 ? ' jw-cards-tray--21' : ''}`}>
                            {playerGroups && playerGroups.length > 0 ? (
                              playerGroups.map((group, gIdx) => {
                                const config = GROUP_CONFIG[group.type] ?? GROUP_CONFIG.INVALID;
                                const barTone =
                                  group.pts === 0
                                    ? 'jw-meld-bar--valid'
                                    : group.type !== 'INVALID'
                                      ? 'jw-meld-bar--amber'
                                      : 'jw-meld-bar--invalid';
                                const groupTitle = `${config.label}${group.pts > 0 ? ` (${group.pts} pts)` : ''}`;
                                return (
                                  <div
                                    key={gIdx}
                                    className="result-card-group jw-card-group"
                                    title={groupTitle}
                                    aria-label={groupTitle}
                                  >
                                    <div className="result-group-fan jw-group-fan">
                                      {group.cards.map((c, cIdx) => (
                                        <div
                                          key={c.instanceId || `${gIdx}-${cIdx}`}
                                          className="result-card-slot jw-card-slot"
                                          style={{ zIndex: cIdx + 1 }}
                                        >
                                          <CardView card={c} wildJoker={gameState.cutJoker} disableId />
                                        </div>
                                      ))}
                                    </div>
                                    <div className={`jw-meld-bar ${barTone}`} />
                                  </div>
                                );
                              })
                            ) : (
                              <div className="result-cards-concealed">
                                Cards concealed (Player dropped or sitting out)
                              </div>
                            )}
                          </div>
                        </div>

                        {/* Col 4: Score */}
                        <div className="jw-cell jw-cell-score">
                          <span className={`jw-score-num${won ? ' jw-score-num--zero' : ''}`}>
                            {won ? 0 : p.score}
                          </span>
                          {isPool && (
                            <span className="jw-cell-sub">{p.cumulativeScore}/{threshold}</span>
                          )}
                          {isDeals && (
                            <span className="jw-cell-sub">{p.chipBalance ?? 0} ch</span>
                          )}
                        </div>

                        {/* Col 5: Won / Net */}
                        <div className="jw-cell jw-cell-won">
                          <span className={rowNetClass}>{rowNetText}</span>
                          {isIntermediateDeal && isPool && !p.isEliminated && (
                            <span className="jw-cell-sub">{p.cumulativeScore}/{threshold} pts</span>
                          )}
                          {!isIntermediateDeal && !isScheduledTournament && !isFreePrivateRoom && (isSettledWinner || splitPayouts?.[p.playerId] != null) && totalCredit > 0 && (
                            <span className="jw-cell-sub jw-cell-sub--win">Credit ₹{formatAmount(totalCredit)}</span>
                          )}
                          {!isIntermediateDeal && !isScheduledTournament && !isFreePrivateRoom && pRefund !== undefined && pRefund > 0 && !isPool && !isDeals && (
                            <span className="jw-cell-sub jw-cell-sub--win">Ref ₹{formatAmount(pRefund)}</span>
                          )}
                        </div>
                      </div>
                    );
                  })}
                </div>
              </div>
            )}
          </main>

          {/* Footer Bar — Cut Joker left, Countdown & Action Buttons right */}
          <footer className="jw-footer">
            <div className="jw-footer-joker">
              <span className="jw-joker-label">Joker</span>
              <CutJokerJesterIcon />
              {gameState.cutJoker && (
                <div className="jw-joker-card-wrap result-row-cards-tray">
                  <CardView card={gameState.cutJoker} wildJoker={gameState.cutJoker} disableId />
                </div>
              )}
              {!isIntermediateDeal && !isScheduledTournament && !isFreePrivateRoom && (
                <span className="jw-pot-meta">
                  Pot ₹{formatAmount(Number(displayGrossPot))} · Fee ₹{formatAmount(Number(displayRake))}
                </span>
              )}
            </div>

            <div className="jw-footer-actions">
              {isIntermediateDeal && (
                <span className="jw-countdown-msg">
                  <RotateCcw size={13} className="his-spin" />
                  {split?.requestedBy
                    ? `Split decision in ${dealCountdown}s`
                    : `Next deal starts in ${dealCountdown}s`}
                </span>
              )}

              {isPool && gameState?.canRejoin && (
                <button
                  type="button"
                  id="btn-bottom-rejoin"
                  className="jw-btn jw-btn--solid-green"
                  onClick={() => {
                    soundEngine.play('click');
                    socketClient.rejoinTable();
                  }}
                >
                  <Sparkles size={14} />
                  Re-Join (₹{rejoinFee})
                </button>
              )}

              {(isPool || isDeals) && onOpenScoreboard && (
                <button
                  type="button"
                  className="jw-btn jw-btn--outline"
                  onClick={() => {
                    soundEngine.play('click');
                    onOpenScoreboard();
                  }}
                >
                  <Layers size={14} />
                  Scoreboard
                </button>
              )}

              {!isIntermediateDeal && isPrivateRoom ? (
                <button
                  type="button"
                  className="jw-btn jw-btn--solid-green"
                  disabled={returningToRoom}
                  onClick={handleReturnToRoomLobby}
                >
                  {returningToRoom ? 'Returning…' : 'Back to Room'}
                </button>
              ) : !isIntermediateDeal && !isScheduledTournament ? (
                <>
                  <span className="jw-countdown-msg" data-testid="play-again-countdown" aria-live="polite">
                    {autoPlayPausedReason === 'insufficient-balance' ? (
                      <>
                        <AlertCircle size={13} color="#fda4af" />
                        <span>Low wallet balance</span>
                      </>
                    ) : (
                      <>
                        <RotateCcw size={13} className="his-spin" />
                        <span>{isStartingNext ? 'Starting next game…' : `Next game in ${autoPlayCountdown}s`}</span>
                      </>
                    )}
                  </span>
                  <button
                    type="button"
                    id="btn-play-again"
                    className="jw-btn jw-btn--solid-green"
                    disabled={isStartingNext}
                    onClick={handleRematch}
                  >
                    {isStartingNext ? 'Starting…' : 'Play Again'}
                  </button>
                </>
              ) : isScheduledTournament ? (
                <button
                  type="button"
                  className="jw-btn jw-btn--outline"
                  onClick={handleLeave}
                >
                  <LogOut size={14} />
                  Leave Table
                </button>
              ) : null}

              {!isScheduledTournament && (
                <button
                  type="button"
                  id="btn-score-leave"
                  className="jw-btn jw-btn--leave"
                  disabled={returningToRoom}
                  onClick={isPrivateRoom && !isIntermediateDeal ? handleLeavePrivateRoom : handleLeave}
                  title={isPrivateRoom && !isIntermediateDeal ? 'Leave Room' : 'Leave Table'}
                >
                  <LogOut size={14} strokeWidth={2.4} />
                  <span>{isPrivateRoom && !isIntermediateDeal ? 'Leave Room' : 'Leave'}</span>
                </button>
              )}
            </div>
          </footer>
        </div>
      </div>
    </div>
  );
};
