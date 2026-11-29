import mongoose, { Schema, Document } from 'mongoose';

export interface ITournamentRoundOutcome extends Document<string> {
  _id: string;
  tournamentId: string;
  roundNumber: number;
  tableId: string;
  winnerId?: string;
  tiedWinnerIds?: string[];
  players?: Array<{
    playerId: string;
    displayName?: string;
    score?: number;
    cumulativeScore?: number;
    chipBalance?: number;
  }>;
  recordedAt?: Date;
}

const TournamentRoundOutcomeSchema = new Schema<ITournamentRoundOutcome>(
  {
    _id: { type: String, required: true },
    tournamentId: { type: String, required: true },
    roundNumber: { type: Number, required: true },
    tableId: { type: String, required: true },
    winnerId: { type: String },
    tiedWinnerIds: { type: [String], default: [] },
    players: { type: [Schema.Types.Mixed], default: [] },
    recordedAt: { type: Date, default: Date.now },
  },
  { collection: 'tournament_round_outcomes', _id: false, versionKey: false, strict: false }
);

TournamentRoundOutcomeSchema.index(
  { tournamentId: 1, roundNumber: 1 },
  { name: 'idx_trn_outcome_round' }
);

export const TournamentRoundOutcome = mongoose.model<ITournamentRoundOutcome>(
  'TournamentRoundOutcome',
  TournamentRoundOutcomeSchema
);
