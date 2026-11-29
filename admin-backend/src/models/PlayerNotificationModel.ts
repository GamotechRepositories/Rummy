import mongoose, { Schema, Document } from 'mongoose';

export interface IPlayerNotification extends Document {
  dedupKey?: string;
  playerId: string;
  type: string;
  tournamentId?: string;
  tournamentTitle?: string;
  variant?: string;
  roundNumber?: number;
  scheduledAt?: Date;
  title: string;
  message: string;
  read: boolean;
  createdAt: Date;
}

const PlayerNotificationSchema = new Schema<IPlayerNotification>(
  {
    dedupKey: { type: String, index: { unique: true, sparse: true } },
    playerId: { type: String, required: true, index: true },
    type: { type: String, required: true, default: 'TOURNAMENT_NEXT_ROUND_SCHEDULED' },
    tournamentId: { type: String, index: true },
    tournamentTitle: { type: String },
    variant: { type: String },
    roundNumber: { type: Number },
    scheduledAt: { type: Date },
    title: { type: String, required: true },
    message: { type: String, required: true },
    read: { type: Boolean, default: false },
    createdAt: { type: Date, default: Date.now, index: true },
  },
  { collection: 'player_notifications', strict: false }
);

export const PlayerNotification = mongoose.model<IPlayerNotification>(
  'PlayerNotification',
  PlayerNotificationSchema
);
