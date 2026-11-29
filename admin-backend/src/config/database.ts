import mongoose from 'mongoose';
import { ENV } from './env';

export async function connectDB(): Promise<void> {
  const safeUri = ENV.MONGODB_URI.replace(/\/\/[^@]+@/, '//***:***@');
  try {
    await mongoose.connect(ENV.MONGODB_URI, {
      serverSelectionTimeoutMS: 5000,
      maxPoolSize: 20,
    });
    console.log(`[AdminDB] Connected to MongoDB at ${safeUri}`);
  } catch (err: any) {
    console.error(`[AdminDB] MongoDB connection error (${safeUri}):`, err.message);
    if (ENV.NODE_ENV === 'production') {
      throw err;
    }
  }
}
