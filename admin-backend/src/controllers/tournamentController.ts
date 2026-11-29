import { Request, Response } from 'express';
import { randomBytes } from 'crypto';
import { Tournament, ITournamentPrize } from '../models/TournamentModel';
import { TournamentEntry } from '../models/TournamentEntryModel';
import { TournamentRoundOutcome } from '../models/TournamentRoundOutcomeModel';
import { PlayerNotification } from '../models/PlayerNotificationModel';
import { Game, GameResult } from '../models/GameModels';
import { AdminAuthRequest } from '../middleware/authMiddleware';

// ─────────────────────────────────────────────────────────────────────────────
// Default prize distribution: top 10% of maxPlayers get paid
// ─────────────────────────────────────────────────────────────────────────────
const DEFAULT_PRIZES: ITournamentPrize[] = [
  { rank: 1, percentage: 100 },
];

// ─────────────────────────────────────────────────────────────────────────────
// GET /api/admin/tournaments  — list all (admin view)
// ─────────────────────────────────────────────────────────────────────────────
export async function listTournaments(req: Request, res: Response): Promise<void> {
  try {
    const { status, variant, limit = 50 } = req.query;
    const filter: any = {};
    if (status) filter.status = status;
    if (variant === 'POINTS_13') {
      filter.variant = 'POINTS_13';
    } else if (variant === 'DEALS_3') {
      filter.$or = [{ variant: 'DEALS_3' }, { variant: { $exists: false } }, { variant: null }];
    }

    const raw = await Tournament.find(filter, {
      registrations: 0,
      checkedInPlayerIds: 0,
      playerActiveTables: 0,
      'rounds.tableOutcomes': 0,
    })
      .sort({ startsAt: -1 })
      .limit(Number(limit))
      .lean();

    const ids = raw.map((t: any) => t.tournamentId).filter(Boolean);
    const agg = ids.length > 0
      ? await TournamentEntry.aggregate([
        { $match: { tournamentId: { $in: ids } } },
        {
          $group: {
            _id: '$tournamentId',
            registered: { $sum: 1 },
            checkedIn: { $sum: { $cond: ['$checkedIn', 1, 0] } },
          },
        },
      ])
      : [];
    const countMap = new Map<string, { registered: number; checkedIn: number }>();
    for (const row of agg) {
      countMap.set(row._id, { registered: row.registered ?? 0, checkedIn: row.checkedIn ?? 0 });
    }

    const tournaments = raw.map((t: any) => {
      const c = countMap.get(t.tournamentId);
      const registeredCount = Math.max(t.registeredCount ?? 0, c?.registered ?? 0);
      const checkedInCount = Math.max(t.checkedInCount ?? 0, c?.checkedIn ?? 0);
      return {
        ...t,
        registeredCount,
        checkedInCount,
        registered: registeredCount,
      };
    });

    res.json({ success: true, count: tournaments.length, tournaments });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// GET /api/admin/tournaments/:id  — single tournament detail (paginated & O(1) safe for 100k+ players)
// ─────────────────────────────────────────────────────────────────────────────
export async function getTournament(req: Request, res: Response): Promise<void> {
  try {
    const tournamentId = req.params.id;
    const t: any = await Tournament.findOne({ tournamentId }).lean();
    if (!t) { res.status(404).json({ success: false, message: 'Tournament not found' }); return; }

    const playerLimit = Math.min(2000, Math.max(50, Number(req.query.playerLimit || 500)));
    const includeAllTables = req.query.includeAllTables === '1' || req.query.includeAllTables === 'true';
    const tableCapPerRound = includeAllTables ? 100000 : 300;
    const searchQ = typeof req.query.search === 'string' ? req.query.search.trim() : '';

    const entryFilter: any = { tournamentId };
    if (searchQ) {
      const rx = new RegExp(searchQ.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'i');
      entryFilter.$or = [{ playerId: rx }, { displayName: rx }];
    }

    const hydratedTableIds: string[] = [];
    for (const r of (t.rounds || [])) {
      for (const tid of (r.tableIds || []).slice(0, tableCapPerRound)) {
        hydratedTableIds.push(tid);
      }
    }

    const [entryStatsAgg, entryList, outcomeStatsAgg, extOutcomes, games, results] = await Promise.all([
      TournamentEntry.aggregate([
        { $match: { tournamentId } },
        {
          $group: {
            _id: null,
            registered: { $sum: 1 },
            checkedIn: { $sum: { $cond: ['$checkedIn', 1, 0] } },
            refunded: { $sum: { $cond: ['$refunded', 1, 0] } },
          },
        },
      ]),
      TournamentEntry.find(entryFilter).sort({ registeredAt: -1 }).limit(playerLimit).lean(),
      TournamentRoundOutcome.aggregate([
        { $match: { tournamentId } },
        { $group: { _id: '$roundNumber', completedCount: { $sum: 1 } } },
      ]),
      hydratedTableIds.length > 0
        ? TournamentRoundOutcome.find({ tournamentId, tableId: { $in: hydratedTableIds } }).lean()
        : Promise.resolve([]),
      hydratedTableIds.length > 0
        ? Game.find({ tableId: { $in: hydratedTableIds } }).lean()
        : Promise.resolve([]),
      hydratedTableIds.length > 0
        ? GameResult.find({ tableId: { $in: hydratedTableIds } }).lean()
        : Promise.resolve([]),
    ]);

    const extOutcomeByTable = new Map<string, any>();
    for (const eo of extOutcomes as any[]) {
      extOutcomeByTable.set(`${eo.roundNumber}:${eo.tableId}`, eo);
    }

    const outcomeCompletedByRound = new Map<number, number>();
    for (const row of outcomeStatsAgg) {
      outcomeCompletedByRound.set(Number(row._id), Number(row.completedCount ?? 0));
    }

    const gamesByTable = new Map<string, any>();
    for (const g of games as any[]) {
      const existing = gamesByTable.get(g.tableId);
      if (!existing || g.status === 'COMPLETED') {
        gamesByTable.set(g.tableId, g);
      }
    }

    const resultsByTable = new Map<string, any[]>();
    for (const gr of results as any[]) {
      if (!resultsByTable.has(gr.tableId)) resultsByTable.set(gr.tableId, []);
      resultsByTable.get(gr.tableId)!.push(gr);
    }

    const displayNameMap = new Map<string, string>();
    for (const reg of (t.registrations || [])) {
      displayNameMap.set(reg.playerId, reg.displayName || reg.playerId);
    }
    for (const e of entryList as any[]) {
      if (e.playerId) {
        displayNameMap.set(e.playerId, e.displayName || e.playerId);
      }
    }

    const extraIds = new Set<string>();
    for (const pid of (t.pendingRoundPlayerIds || []).slice(0, 1000)) {
      if (pid && !displayNameMap.has(pid)) extraIds.add(pid);
    }
    for (const fr of (t.finalRankings || [])) {
      if (fr?.playerId && fr.displayName) displayNameMap.set(fr.playerId, fr.displayName);
    }
    if (extraIds.size > 0) {
      const extraEntries = await TournamentEntry.find(
        { tournamentId, playerId: { $in: Array.from(extraIds) } },
        { playerId: 1, displayName: 1 }
      ).lean();
      for (const ee of extraEntries as any[]) {
        displayNameMap.set(ee.playerId, ee.displayName || ee.playerId);
      }
    }

    const isPoints = t.variant === 'POINTS_13';

    // Build per-round table breakdowns (merging TournamentRoundOutcome + legacy tableOutcomes + Game/GameResult)
    const roundDetails = (t.rounds || []).map((r: any) => {
      const qualifiedList: string[] = r.qualifiedPlayerIds || [];
      const qualifiedSet = new Set<string>(qualifiedList.slice(0, 5000));
      const legacyOutcomesMap: Record<string, any> = r.tableOutcomes || {};
      const tableWinnerIds = new Set<string>();
      const roundWinners: any[] = [];
      const playerStatsMap = new Map<string, any>();

      const allRoundTables: string[] = r.tableIds || [];
      const shownTableIds = allRoundTables.slice(0, tableCapPerRound);

      const tables = shownTableIds.map((tableId: string) => {
        const g = gamesByTable.get(tableId);
        const tableResults = resultsByTable.get(tableId) || [];
        const outcome = extOutcomeByTable.get(`${r.roundNumber}:${tableId}`) || legacyOutcomesMap[tableId];
        const outcomePlayers: any[] = Array.isArray(outcome?.players) ? outcome.players : [];
        const tiedSet = new Set<string>(Array.isArray(outcome?.tiedWinnerIds) ? outcome.tiedWinnerIds : []);
        const resultStatusByPlayer = new Map<string, string>();
        for (const pr of tableResults) {
          if (pr?.playerId && pr?.status) {
            resultStatusByPlayer.set(pr.playerId, pr.status);
          }
        }
        for (const gp of (g?.players || [])) {
          if (gp?.playerId && gp?.status && !resultStatusByPlayer.has(gp.playerId)) {
            resultStatusByPlayer.set(gp.playerId, gp.status);
          }
        }

        const rawPlayers = outcomePlayers.length > 0
          ? outcomePlayers.map((op: any) => {
            const won = outcome?.winnerId === op.playerId || tiedSet.has(op.playerId);
            return {
              playerId: op.playerId,
              displayName: op.displayName || displayNameMap.get(op.playerId) || op.playerId,
              finalScore: op.score ?? 0,
              chipBalance: op.chipBalance ?? 0,
              won,
              qualified: qualifiedSet.has(op.playerId),
              status: resultStatusByPlayer.get(op.playerId) || (won ? 'WON' : 'FINISHED'),
            };
          })
          : tableResults.length > 0
            ? tableResults.map((pr: any) => ({
              playerId: pr.playerId,
              displayName: pr.displayName || displayNameMap.get(pr.playerId) || pr.playerId,
              finalScore: pr.finalScore ?? 0,
              chipBalance: 0,
              won: Boolean(pr.won) || g?.winnerPlayerId === pr.playerId,
              qualified: qualifiedSet.has(pr.playerId),
              status: pr.status || 'FINISHED',
            }))
            : (g?.players || []).map((gp: any) => ({
              playerId: gp.playerId,
              displayName: gp.displayName || displayNameMap.get(gp.playerId) || gp.playerId,
              finalScore: gp.cumulativeScore ?? gp.score ?? 0,
              chipBalance: gp.chipBalance ?? 0,
              won: g?.winnerPlayerId === gp.playerId,
              qualified: qualifiedSet.has(gp.playerId),
              status: gp.status || 'PLAYED',
            }));

        const winnerId = outcome?.winnerId || g?.winnerPlayerId || rawPlayers.find((p: any) => p.won)?.playerId || null;
        const players = [...rawPlayers].sort((a: any, b: any) => {
          if (winnerId) {
            if (a.playerId === winnerId) return -1;
            if (b.playerId === winnerId) return 1;
          }
          return isPoints
            ? (a.finalScore ?? 0) - (b.finalScore ?? 0)
            : (b.chipBalance ?? 0) - (a.chipBalance ?? 0);
        });

        const tableCompleted = Boolean(winnerId) || g?.status === 'COMPLETED' || r.status === 'DONE';
        if (winnerId) {
          tableWinnerIds.add(winnerId);
          const winEntry = players.find((p: any) => p.playerId === winnerId);
          roundWinners.push({
            playerId: winnerId,
            displayName: winEntry?.displayName || displayNameMap.get(winnerId) || winnerId,
            tableId,
            score: winEntry?.finalScore ?? 0,
            chipBalance: winEntry?.chipBalance ?? 0,
          });
        }
        for (const p of players) {
          playerStatsMap.set(p.playerId, {
            ...p,
            tableId,
          });
        }

        return {
          tableId,
          gameId: g?.gameId || null,
          status: tableCompleted ? 'COMPLETED' : (g?.status || 'RUNNING'),
          winnerPlayerId: winnerId,
          winnerName: winnerId ? (displayNameMap.get(winnerId) || winnerId) : null,
          players,
        };
      });

      const shownCompleted = tables.filter((tbl: any) => tbl.status === 'COMPLETED').length;
      const extRoundCompleted = outcomeCompletedByRound.get(r.roundNumber) ?? 0;
      const completedTableCount = r.status === 'DONE'
        ? allRoundTables.length
        : Math.max(shownCompleted, extRoundCompleted);
      const allTablesFinished = allRoundTables.length > 0 && completedTableCount >= allRoundTables.length;

      const eligiblePlayers = qualifiedList.slice(0, 1000).map((pid: string) => {
        const st = playerStatsMap.get(pid);
        const isWinner = tableWinnerIds.has(pid) || Boolean(st?.won);
        return {
          playerId: pid,
          displayName: st?.displayName || displayNameMap.get(pid) || pid,
          tableId: st?.tableId || null,
          isTableWinner: isWinner,
          reason: isWinner ? 'Table Winner' : 'Wildcard Qualifier',
          score: st?.finalScore ?? 0,
          chipBalance: st?.chipBalance ?? 0,
        };
      });

      return {
        roundNumber: r.roundNumber,
        status: r.status,
        startedAt: r.startedAt,
        finishedAt: r.finishedAt,
        tableCount: allRoundTables.length,
        completedTableCount,
        allTablesFinished,
        qualifiedPlayerIds: qualifiedList,
        winners: roundWinners,
        eligiblePlayers,
        tables,
      };
    });

    const latestDoneRound = [...roundDetails].reverse().find((rd: any) => rd.status === 'DONE');
    const pendingNextRound = t.awaitingNextRoundSchedule
      ? {
        awaitingNextRoundSchedule: true,
        pendingRoundNumber: t.pendingRoundNumber ?? null,
        nextRoundScheduledAt: t.nextRoundScheduledAt ?? null,
        nextRoundNotificationSentAt: t.nextRoundNotificationSentAt ?? null,
        eligibleCount: (t.pendingRoundPlayerIds || []).length,
        eligiblePlayers: (t.pendingRoundPlayerIds || []).slice(0, 1000).map((pid: string) => {
          const fromRound = latestDoneRound?.eligiblePlayers?.find((ep: any) => ep.playerId === pid);
          return fromRound || {
            playerId: pid,
            displayName: displayNameMap.get(pid) || pid,
            tableId: null,
            isTableWinner: false,
            reason: 'Qualified',
            score: 0,
            chipBalance: 0,
          };
        }),
      }
      : null;

    const rankingMap = new Map<string, any>();
    for (const fr of (t.finalRankings || [])) {
      rankingMap.set(fr.playerId, fr);
    }

    let playerProfiles: any[];
    if ((entryList as any[]).length > 0) {
      playerProfiles = (entryList as any[]).map((entry: any) => {
        const roundHistory: any[] = [];
        for (const rd of roundDetails) {
          for (const tbl of rd.tables) {
            const found = tbl.players.find((p: any) => p.playerId === entry.playerId);
            if (found) {
              roundHistory.push({
                roundNumber: rd.roundNumber,
                tableId: tbl.tableId,
                gameId: tbl.gameId,
                finalScore: found.finalScore,
                won: found.won,
                qualified: found.qualified,
                status: found.status,
              });
            }
          }
        }
        const rankEntry = rankingMap.get(entry.playerId);
        return {
          playerId: entry.playerId,
          displayName: entry.displayName || entry.playerId,
          operatorId: entry.operatorId || 'DEFAULT',
          registeredAt: entry.registeredAt,
          checkedIn: Boolean(entry.checkedIn),
          refunded: Boolean(entry.refunded),
          finalRank: rankEntry?.rank ?? entry.finalRank ?? null,
          prizeRs: rankEntry?.prizeRs ?? entry.prizeRs ?? 0,
          roundHistory,
        };
      });
    } else {
      const checkedInSet = new Set<string>(t.checkedInPlayerIds || []);
      playerProfiles = (t.registrations || []).slice(0, playerLimit).map((reg: any) => {
        const roundHistory: any[] = [];
        for (const rd of roundDetails) {
          for (const tbl of rd.tables) {
            const found = tbl.players.find((p: any) => p.playerId === reg.playerId);
            if (found) {
              roundHistory.push({
                roundNumber: rd.roundNumber,
                tableId: tbl.tableId,
                gameId: tbl.gameId,
                finalScore: found.finalScore,
                won: found.won,
                qualified: found.qualified,
                status: found.status,
              });
            }
          }
        }
        const rankEntry = rankingMap.get(reg.playerId);
        return {
          playerId: reg.playerId,
          displayName: reg.displayName || reg.playerId,
          operatorId: reg.operatorId || 'DEFAULT',
          registeredAt: reg.registeredAt,
          checkedIn: checkedInSet.has(reg.playerId),
          refunded: Boolean(reg.refunded),
          finalRank: rankEntry?.rank ?? null,
          prizeRs: rankEntry?.prizeRs ?? 0,
          roundHistory,
        };
      });
    }

    const aggStats = entryStatsAgg[0] || { registered: 0, checkedIn: 0, refunded: 0 };
    const registeredCount = Math.max(
      t.registeredCount ?? 0,
      aggStats.registered ?? 0,
      (t.registrations || []).length
    );
    const checkedInCount = Math.max(
      t.checkedInCount ?? 0,
      aggStats.checkedIn ?? 0,
      (t.checkedInPlayerIds || []).length
    );
    const refundedCount = Math.max(
      aggStats.refunded ?? 0,
      (t.registrations || []).filter((r: any) => r.refunded).length
    );

    res.json({
      success: true,
      tournament: {
        ...t,
        registrations: undefined,
        checkedInPlayerIds: undefined,
        playerActiveTables: undefined,
        registeredCount,
        checkedInCount,
      },
      roundDetails,
      playerProfiles,
      pendingNextRound,
      summaryCounts: {
        registeredCount,
        checkedInCount,
        refundedCount,
        playerSampleCount: playerProfiles.length,
        truncatedPlayers: registeredCount > playerProfiles.length,
      },
    });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// POST /api/admin/tournaments  — create tournament (admin only)
// ─────────────────────────────────────────────────────────────────────────────
export async function createTournament(req: AdminAuthRequest, res: Response): Promise<void> {
  try {
    const {
      title,
      variant,
      minPlayers,
      maxPlayers,
      entryFeeRs,
      fixedPrizeRs,
      checkInWindowMinutes,
      prizes,
      registrationStartsAt,
      registrationEndsAt,
      startsAt,
      operatorScope,
    } = req.body;

    // Validate min/max are multiples of 6
    if (minPlayers % 6 !== 0 || maxPlayers % 6 !== 0) {
      res.status(400).json({ success: false, message: 'minPlayers and maxPlayers must be multiples of 6.' });
      return;
    }
    if (minPlayers < 6 || maxPlayers < minPlayers) {
      res.status(400).json({ success: false, message: 'minPlayers must be ≥ 6 and maxPlayers must be ≥ minPlayers.' });
      return;
    }

    const resolvedVariant = variant === 'POINTS_13' ? 'POINTS_13' : 'DEALS_3';

    const tournament = await Tournament.create({
      tournamentId: `TRN-${randomBytes(4).toString('hex').toUpperCase()}`,
      title,
      variant: resolvedVariant,
      minPlayers: Number(minPlayers),
      maxPlayers: Number(maxPlayers),
      entryFeeRs: Number(entryFeeRs ?? 0),
      fixedPrizeRs: Number(fixedPrizeRs ?? 0),
      checkInWindowMinutes: Number(checkInWindowMinutes ?? 5),
      prizes: prizes && prizes.length > 0 ? prizes : DEFAULT_PRIZES,
      registrationStartsAt: new Date(registrationStartsAt),
      registrationEndsAt: new Date(registrationEndsAt),
      startsAt: new Date(startsAt),
      operatorScope: operatorScope ?? 'ALL',
      status: 'DRAFT',
      createdByAdminId: req.adminUser?.id ?? 'unknown',
    });

    res.status(201).json({ success: true, tournament });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// PATCH /api/admin/tournaments/:id  — update (title, times, fees, minMax — only before RUNNING)
// ─────────────────────────────────────────────────────────────────────────────
export async function updateTournament(req: AdminAuthRequest, res: Response): Promise<void> {
  try {
    const t = await Tournament.findOne({ tournamentId: req.params.id });
    if (!t) { res.status(404).json({ success: false, message: 'Tournament not found' }); return; }
    if (['RUNNING', 'COMPLETED'].includes(t.status)) {
      res.status(400).json({ success: false, message: 'Cannot edit a tournament that is already RUNNING or COMPLETED.' });
      return;
    }

    const allowed = ['title', 'minPlayers', 'maxPlayers', 'entryFeeRs', 'fixedPrizeRs',
      'checkInWindowMinutes', 'prizes', 'registrationStartsAt', 'registrationEndsAt',
      'startsAt', 'operatorScope'];
    for (const key of allowed) {
      if (req.body[key] !== undefined) {
        (t as any)[key] = req.body[key];
      }
    }
    if (req.body.checkInWindowMinutes !== undefined) {
      t.checkInWindowMinutes = Math.max(1, Number(req.body.checkInWindowMinutes));
      if (t.status === 'STARTING' && t.startsAt) {
        t.checkInEndsAt = new Date(new Date(t.startsAt).getTime() + t.checkInWindowMinutes * 60_000);
      }
    }
    if (req.body.minPlayers !== undefined && req.body.minPlayers % 6 !== 0) {
      res.status(400).json({ success: false, message: 'minPlayers must be a multiple of 6.' });
      return;
    }
    if (req.body.maxPlayers !== undefined && req.body.maxPlayers % 6 !== 0) {
      res.status(400).json({ success: false, message: 'maxPlayers must be a multiple of 6.' });
      return;
    }

    await t.save();
    res.json({ success: true, tournament: t });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// POST /api/admin/tournaments/:id/publish  — set status REGISTERING
// ─────────────────────────────────────────────────────────────────────────────
export async function publishTournament(req: AdminAuthRequest, res: Response): Promise<void> {
  try {
    const t = await Tournament.findOne({ tournamentId: req.params.id });
    if (!t) { res.status(404).json({ success: false, message: 'Tournament not found' }); return; }
    if (t.status !== 'DRAFT') {
      res.status(400).json({ success: false, message: `Tournament is already ${t.status}` });
      return;
    }
    t.status = 'REGISTERING';
    await t.save();
    res.json({ success: true, message: 'Tournament published and open for registration.', tournament: t });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// POST /api/admin/tournaments/:id/cancel  — admin force-cancel with full refund
// ─────────────────────────────────────────────────────────────────────────────
export async function cancelTournament(req: AdminAuthRequest, res: Response): Promise<void> {
  try {
    const t = await Tournament.findOne({ tournamentId: req.params.id });
    if (!t) { res.status(404).json({ success: false, message: 'Tournament not found' }); return; }
    if (t.status === 'COMPLETED' || t.status === 'CANCELLED') {
      res.status(400).json({ success: false, message: `Tournament is already ${t.status}` });
      return;
    }

    t.status = 'CANCELLED';
    t.cancelledReason = req.body.reason || 'Cancelled by administrator';

    // Reset refunded flags so game-service credits all registered players idempotently
    for (const reg of t.registrations) {
      reg.refunded = false;
    }
    await t.save();
    await TournamentEntry.updateMany({ tournamentId: t.tournamentId }, { $set: { refunded: false } });
    const entryCount = await TournamentEntry.countDocuments({ tournamentId: t.tournamentId });
    const refundCount = Math.max(t.registeredCount ?? 0, t.registrations.length, entryCount);

    res.json({
      success: true,
      message: `Tournament cancelled. ${refundCount} players will receive full refund.`,
      refundCount,
    });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// GET /api/admin/tournaments/:id/registrations  — paginated registered players
// ─────────────────────────────────────────────────────────────────────────────
export async function getTournamentRegistrations(req: Request, res: Response): Promise<void> {
  try {
    const tournamentId = req.params.id;
    const limit = Math.min(2000, Math.max(20, Number(req.query.limit || 200)));
    const t = await Tournament.findOne(
      { tournamentId },
      { tournamentId: 1, status: 1, minPlayers: 1, maxPlayers: 1, registeredCount: 1, registrations: { $slice: limit } }
    ).lean();
    if (!t) { res.status(404).json({ success: false, message: 'Tournament not found' }); return; }

    const [entryCount, entries] = await Promise.all([
      TournamentEntry.countDocuments({ tournamentId }),
      TournamentEntry.find({ tournamentId }).sort({ registeredAt: -1 }).limit(limit).lean(),
    ]);

    const registrations = entries.length > 0 ? entries : (t.registrations || []);
    const registered = Math.max(t.registeredCount ?? 0, entryCount, (t.registrations || []).length);

    res.json({
      success: true,
      tournamentId: t.tournamentId,
      status: t.status,
      registered,
      minPlayers: t.minPlayers,
      maxPlayers: t.maxPlayers,
      registrations,
    });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// POST /api/tournaments/:id/register  — PUBLIC: player registers (scale-safe fallback)
// ─────────────────────────────────────────────────────────────────────────────
export async function registerPlayer(req: Request, res: Response): Promise<void> {
  try {
    const tournamentId = req.params.id;
    const { playerId, displayName, operatorId, entryTxnId } = req.body;
    if (!playerId || !entryTxnId) {
      res.status(400).json({ success: false, message: 'playerId and entryTxnId are required.' });
      return;
    }

    const tMeta = await Tournament.findOne({ tournamentId }, {
      tournamentId: 1, status: 1, maxPlayers: 1, entryFeeRs: 1, fixedPrizeRs: 1, registeredCount: 1,
    }).lean();
    if (!tMeta) { res.status(404).json({ success: false, message: 'Tournament not found' }); return; }
    if (tMeta.status !== 'REGISTERING') {
      res.status(400).json({ success: false, message: `Registration is not open. Status: ${tMeta.status}` });
      return;
    }

    const compositeId = `${tournamentId}_${playerId}`;
    const existing = await TournamentEntry.findById(compositeId).lean();
    if (existing) {
      res.status(409).json({ success: false, message: 'Player already registered.' });
      return;
    }

    const reserved = await Tournament.findOneAndUpdate(
      {
        tournamentId,
        status: 'REGISTERING',
        $or: [{ registeredCount: { $lt: tMeta.maxPlayers } }, { registeredCount: { $exists: false } }],
      },
      {
        $inc: {
          registeredCount: 1,
          grossPoolRs: tMeta.entryFeeRs ?? 0,
          platformProfitRs: tMeta.entryFeeRs ?? 0,
        },
      },
      { new: true }
    );
    if (!reserved) {
      res.status(400).json({ success: false, message: 'Tournament is full or registration closed.' });
      return;
    }

    try {
      await TournamentEntry.create({
        _id: compositeId,
        tournamentId,
        playerId,
        displayName: displayName || playerId,
        operatorId: operatorId || 'DEFAULT',
        registeredAt: new Date(),
        entryTxnId,
        refunded: false,
        checkedIn: false,
      });
    } catch (dupErr: any) {
      await Tournament.updateOne(
        { tournamentId },
        {
          $inc: {
            registeredCount: -1,
            grossPoolRs: -(tMeta.entryFeeRs ?? 0),
            platformProfitRs: -(tMeta.entryFeeRs ?? 0),
          },
        }
      );
      if (dupErr?.code === 11000) {
        res.status(409).json({ success: false, message: 'Player already registered.' });
        return;
      }
      throw dupErr;
    }

    res.json({
      success: true,
      message: 'Registration successful.',
      registered: reserved.registeredCount ?? 1,
      maxPlayers: tMeta.maxPlayers,
    });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// POST /api/admin/tournaments/:id/schedule-next-round
// Schedules the next round after all tables in current round end and sends
// bulk notifications strictly to the eligible advancing players.
// ─────────────────────────────────────────────────────────────────────────────
export async function scheduleNextRound(req: AdminAuthRequest, res: Response): Promise<void> {
  try {
    const t = await Tournament.findOne({ tournamentId: req.params.id }, {
      registrations: 0,
      checkedInPlayerIds: 0,
      playerActiveTables: 0,
      'rounds.tableOutcomes': 0,
    });
    if (!t) { res.status(404).json({ success: false, message: 'Tournament not found' }); return; }
    if (t.status !== 'RUNNING') {
      res.status(400).json({ success: false, message: `Tournament is not RUNNING (status: ${t.status}).` });
      return;
    }
    if (!t.awaitingNextRoundSchedule || !t.pendingRoundNumber) {
      res.status(400).json({ success: false, message: 'Tournament is not awaiting next round scheduling yet.' });
      return;
    }
    let eligibleIds = Array.from(new Set((t.pendingRoundPlayerIds || []).filter(Boolean)));
    if (eligibleIds.length < 2) {
      const qualEntries = await TournamentEntry.find(
        { tournamentId: t.tournamentId, qualifiedForNextRound: true },
        { playerId: 1 }
      ).lean();
      eligibleIds = Array.from(new Set(qualEntries.map((e: any) => e.playerId).filter(Boolean)));
    }
    if (eligibleIds.length < 2) {
      res.status(400).json({ success: false, message: 'At least 2 eligible players are required for the next round.' });
      return;
    }
    const latestRound = (t.rounds || [])[t.rounds.length - 1];
    if (!latestRound || latestRound.status !== 'DONE') {
      res.status(400).json({ success: false, message: 'All tables in the current round must finish before scheduling the next round.' });
      return;
    }

    const { scheduledAt, startNow } = req.body || {};
    const targetDate = startNow ? new Date() : new Date(scheduledAt);
    if (!scheduledAt && !startNow) {
      res.status(400).json({ success: false, message: 'scheduledAt (ISO date/time) or startNow is required.' });
      return;
    }
    if (isNaN(targetDate.getTime())) {
      res.status(400).json({ success: false, message: 'Invalid scheduledAt date/time.' });
      return;
    }

    t.nextRoundScheduledAt = targetDate;
    t.nextRoundScheduledByAdminId = req.adminUser?.id ?? 'admin';
    t.nextRoundNotificationSentAt = new Date();
    await t.save();

    const timeLabel = new Intl.DateTimeFormat('en-IN', {
      dateStyle: 'medium',
      timeStyle: 'short',
      timeZone: 'Asia/Kolkata',
    }).format(targetDate);

    const notifTitle = `Round ${t.pendingRoundNumber} Scheduled — ${t.title}`;
    const notifMessage = startNow
      ? `You are eligible for Round ${t.pendingRoundNumber} of ${t.title}. Your next round is starting now!`
      : `You are eligible for Round ${t.pendingRoundNumber} of ${t.title}. Next round starts at ${timeLabel} IST.`;

    const nowDate = new Date();
    for (let i = 0; i < eligibleIds.length; i += 1000) {
      const chunk = eligibleIds.slice(i, i + 1000);
      const ops = chunk.map((playerId) => {
        const dedupKey = `TRN_NEXT_ROUND_${t.tournamentId}_R${t.pendingRoundNumber}_${playerId}`;
        return {
          updateOne: {
            filter: { dedupKey },
            update: {
              $set: {
                dedupKey,
                playerId,
                type: 'TOURNAMENT_NEXT_ROUND_SCHEDULED',
                tournamentId: t.tournamentId,
                tournamentTitle: t.title,
                variant: t.variant,
                roundNumber: t.pendingRoundNumber ?? undefined,
                scheduledAt: targetDate,
                title: notifTitle,
                message: notifMessage,
                read: false,
              },
              $setOnInsert: { createdAt: nowDate },
            },
            upsert: true,
          },
        };
      });
      await PlayerNotification.bulkWrite(ops, { ordered: false });
    }

    res.json({
      success: true,
      message: `Round ${t.pendingRoundNumber} scheduled for ${timeLabel} IST. Notified ${eligibleIds.length} eligible players.`,
      tournamentId: t.tournamentId,
      nextRoundNumber: t.pendingRoundNumber,
      scheduledAt: targetDate,
      notifiedCount: eligibleIds.length,
    });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// GET /api/tournaments  — PUBLIC: list REGISTERING/STARTING/RUNNING tournaments
// ─────────────────────────────────────────────────────────────────────────────
export async function listPublicTournaments(req: Request, res: Response): Promise<void> {
  try {
    const tournaments = await Tournament.find(
      { status: { $in: ['REGISTERING', 'STARTING', 'RUNNING'] } },
      {
        tournamentId: 1, title: 1, variant: 1, entryFeeRs: 1, fixedPrizeRs: 1,
        minPlayers: 1, maxPlayers: 1, registeredCount: 1, checkedInCount: 1,
        registrationStartsAt: 1, registrationEndsAt: 1, startsAt: 1, status: 1,
      }
    ).sort({ startsAt: 1 }).limit(20).lean();

    const result = tournaments.map((t: any) => ({
      tournamentId: t.tournamentId,
      title: t.title,
      variant: t.variant,
      entryFeeRs: t.entryFeeRs,
      prizePoolRs: t.fixedPrizeRs,
      isGuaranteed: true,
      minPlayers: t.minPlayers,
      maxPlayers: t.maxPlayers,
      registered: t.registeredCount ?? (t.registrations ?? []).length,
      checkedInCount: t.checkedInCount ?? 0,
      registrationStartsAt: t.registrationStartsAt,
      registrationEndsAt: t.registrationEndsAt,
      startsAt: t.startsAt,
      status: t.status,
    }));

    res.json({ success: true, tournaments: result });
  } catch (err: any) {
    res.status(500).json({ success: false, message: err.message });
  }
}
