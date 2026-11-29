import mongoose, { Schema, Document } from 'mongoose';

export interface ITournamentEntry extends Document<string> {
  _id: string;
  tournamentId: string;
  playerId: string;
  displayName?: string;
  operatorId?: string;
  registeredAt?: Date;
  entryTxnId?: string;
  refunded?: boolean;
  checkedIn?: boolean;
  checkedInAt?: Date;
  activeTableId?: string | null;
  eliminated?: boolean;
  qualifiedForNextRound?: boolean;
  finalRank?: number | null;
  prizeRs?: number;
  prizeCredited?: boolean;
}

const TournamentEntrySchema = new Schema<ITournamentEntry>(
  {
    _id: { type: String, required: true },
    tournamentId: { type: String, required: true },
    playerId: { type: String, required: true },
    displayName: { type: String, default: '' },
    operatorId: { type: String, default: 'DEFAULT' },
    registeredAt: { type: Date, default: Date.now },
    entryTxnId: { type: String },
    refunded: { type: Boolean, default: false },
    checkedIn: { type: Boolean, default: false },
    checkedInAt: { type: Date },
    activeTableId: { type: String, default: null },
    eliminated: { type: Boolean, default: false },
    qualifiedForNextRound: { type: Boolean, default: false },
    finalRank: { type: Number, default: null },
    prizeRs: { type: Number, default: 0 },
    prizeCredited: { type: Boolean, default: false },
  },
  { collection: 'tournament_entries', _id: false, versionKey: false, strict: false }
);

TournamentEntrySchema.index({ tournamentId: 1, checkedIn: 1 }, { name: 'idx_trn_entry_checkin' });
TournamentEntrySchema.index({ tournamentId: 1, refunded: 1 }, { name: 'idx_trn_entry_refund' });
TournamentEntrySchema.index({ tournamentId: 1, qualifiedForNextRound: 1 }, { name: 'idx_trn_entry_qualified' });
TournamentEntrySchema.index({ playerId: 1, registeredAt: -1 }, { name: 'idx_trn_entry_player' });

export const TournamentEntry = mongoose.model<ITournamentEntry>(
  'TournamentEntry',
  TournamentEntrySchema
);
