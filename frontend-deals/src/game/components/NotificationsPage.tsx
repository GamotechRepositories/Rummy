import React, { useCallback, useEffect, useState } from 'react';
import { ArrowLeft, Bell, Calendar, CheckCheck, Clock, RefreshCw, Trophy } from 'lucide-react';
import { useGameStore } from '../store/useGameStore';
import { getApiBaseUrl } from '../utils/apiConfig';
import { authFetch } from '../utils/authClient';
import { soundEngine } from '../audio/soundEngine';

export interface PlayerNotificationItem {
  id: string;
  playerId: string;
  type: string;
  tournamentId?: string;
  tournamentTitle?: string;
  variant?: string;
  roundNumber?: number;
  scheduledAt?: string;
  title: string;
  message: string;
  read: boolean;
  createdAt?: string;
}

interface NotificationsPageProps {
  onBack: () => void;
  onOpenTournaments?: () => void;
  onUnreadChange?: (count: number) => void;
}

function formatDateTime(iso?: string): string {
  if (!iso) return '—';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '—';
  return d.toLocaleString('en-IN', {
    day: 'numeric',
    month: 'short',
    year: 'numeric',
    hour: 'numeric',
    minute: '2-digit',
  });
}

function formatRemaining(iso?: string, nowMs = Date.now()): string | null {
  if (!iso) return null;
  const target = new Date(iso).getTime();
  if (Number.isNaN(target)) return null;
  const diff = target - nowMs;
  if (diff <= 0) return 'Match starting / open now';
  const h = Math.floor(diff / 3600000);
  const m = Math.floor((diff % 3600000) / 60000);
  const s = Math.floor((diff % 60000) / 1000);
  return h > 0 ? `Starts in ${h}h ${m}m ${s}s` : `Starts in ${m}m ${s}s`;
}

function formatVariantTag(variant?: string): string {
  const upper = (variant ?? '').toUpperCase();
  if (upper === 'POINTS_13') return 'Point Rummy';
  if (upper === 'DEALS_3') return '3 Deals';
  if (upper === 'DEALS_2') return '2 Deals';
  return upper || 'Tournament';
}

export const NotificationsPage: React.FC<NotificationsPageProps> = ({
  onBack,
  onOpenTournaments,
  onUnreadChange,
}) => {
  const playerId = useGameStore((s) => s.playerId);
  const [notifications, setNotifications] = useState<PlayerNotificationItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [nowMs, setNowMs] = useState(() => Date.now());

  useEffect(() => {
    const id = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(id);
  }, []);

  const fetchList = useCallback(async (silent = false) => {
    if (!playerId) {
      if (!silent) setLoading(false);
      return;
    }
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/notifications?playerId=${encodeURIComponent(playerId)}`);
      if (!res.ok) {
        setError(`Could not load notifications (HTTP ${res.status}).`);
        return;
      }
      const data = await res.json();
      if (!data.success) {
        setError(data.message || 'Could not load notifications.');
        return;
      }
      const list: PlayerNotificationItem[] = data.notifications || [];
      setNotifications(list);
      setError(null);
      const unread = Number(data.unreadCount ?? list.filter((n) => !n.read).length);
      onUnreadChange?.(unread);
    } catch {
      setError('Unable to reach server for notifications.');
    } finally {
      setLoading(false);
      setRefreshing(false);
    }
  }, [playerId, onUnreadChange]);

  useEffect(() => {
    let active = true;
    const initLoad = async () => {
      if (!playerId) {
        if (active) setLoading(false);
        return;
      }
      await fetchList(true);
    };
    void initLoad();
    return () => { active = false; };
  }, [playerId, fetchList]);

  const handleMarkRead = async (id: string) => {
    if (!playerId) return;
    soundEngine.play('click');
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/notifications/${encodeURIComponent(id)}/read`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ playerId }),
      });
      if (res.ok) {
        const data = await res.json();
        setNotifications((prev) => prev.map((n) => (n.id === id ? { ...n, read: true } : n)));
        if (typeof data.unreadCount === 'number') {
          onUnreadChange?.(data.unreadCount);
        }
      }
    } catch {
      // ignore
    }
  };

  const handleMarkAllRead = async () => {
    if (!playerId) return;
    soundEngine.play('click');
    try {
      const res = await authFetch(`${getApiBaseUrl()}/api/notifications/read-all`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ playerId }),
      });
      if (res.ok) {
        setNotifications((prev) => prev.map((n) => ({ ...n, read: true })));
        onUnreadChange?.(0);
      }
    } catch {
      // ignore
    }
  };

  const unreadCount = notifications.filter((n) => !n.read).length;

  return (
    <div className="stake-panel his-panel">
      <div className="his-topbar-row">
        <button
          type="button"
          className="stake-back"
          onClick={() => {
            soundEngine.play('click');
            onBack();
          }}
        >
          <span className="stake-back-icon" aria-hidden="true">
            <ArrowLeft size={14} strokeWidth={2.75} />
          </span>
          Back to Lobby
        </button>

        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          {unreadCount > 0 && (
            <button
              type="button"
              className="his-refresh-btn"
              onClick={() => void handleMarkAllRead()}
              title="Mark all notifications as read"
            >
              <CheckCheck size={14} />
              <span>Mark All Read</span>
            </button>
          )}
          <button
            type="button"
            className="his-refresh-btn"
            disabled={refreshing}
            onClick={() => {
              soundEngine.play('click');
              setRefreshing(true);
              void fetchList(true);
            }}
            aria-label="Refresh notifications"
            title="Refresh"
          >
            <RefreshCw size={14} className={refreshing ? 'his-spin' : undefined} />
            <span>Refresh</span>
          </button>
        </div>
      </div>

      <div className="stake-card his-card">
        <div className="stake-ribbon">NOTIFICATIONS</div>

        <div className="his-scroll" style={{ marginTop: 10 }}>
          {loading ? (
            <div className="his-empty">Loading notifications…</div>
          ) : error ? (
            <div className="his-empty his-empty--error">{error}</div>
          ) : notifications.length === 0 ? (
            <div className="his-empty notif-empty-box">
              <Bell size={28} style={{ color: '#d4af37', marginBottom: 8, opacity: 0.85 }} />
              <div style={{ fontWeight: 700, color: '#fef3c7', marginBottom: 4 }}>No notifications yet</div>
              <div style={{ fontSize: 12, opacity: 0.78 }}>
                When you qualify for the next tournament round and Admin schedules it, your match timing will appear here.
              </div>
            </div>
          ) : (
            <div className="notif-list">
              {notifications.map((n) => {
                const remaining = formatRemaining(n.scheduledAt, nowMs);
                return (
                  <div key={n.id} className={`notif-card${!n.read ? ' unread' : ''}`}>
                    <div className="notif-card-head">
                      <div className="notif-card-title-wrap">
                        {!n.read && <span className="notif-unread-dot" aria-label="Unread" />}
                        <Trophy size={15} style={{ color: '#fbbf24', flexShrink: 0 }} />
                        <strong className="notif-card-title">{n.title}</strong>
                      </div>
                      <div className="notif-card-tags">
                        {n.variant && <span className="his-row-tag">{formatVariantTag(n.variant)}</span>}
                        {n.roundNumber && <span className="his-badge his-badge--won">Round {n.roundNumber}</span>}
                      </div>
                    </div>

                    <p className="notif-card-msg">{n.message}</p>

                    {n.scheduledAt && (
                      <div className="notif-schedule-strip">
                        <span>
                          <Calendar size={13} style={{ verticalAlign: 'middle', marginRight: 5 }} />
                          Scheduled Start: <strong>{formatDateTime(n.scheduledAt)}</strong>
                        </span>
                        {remaining && (
                          <span className="notif-countdown-chip">
                            <Clock size={12} style={{ verticalAlign: 'middle', marginRight: 4 }} />
                            {remaining}
                          </span>
                        )}
                      </div>
                    )}

                    <div className="notif-card-foot">
                      <span className="his-row-date">Received: {formatDateTime(n.createdAt)}</span>
                      <div style={{ display: 'flex', gap: 8 }}>
                        {!n.read && (
                          <button
                            type="button"
                            className="notif-action-btn"
                            onClick={() => void handleMarkRead(n.id)}
                          >
                            Mark Read
                          </button>
                        )}
                        {onOpenTournaments && n.tournamentId && (
                          <button
                            type="button"
                            className="notif-action-btn notif-action-btn--primary"
                            onClick={() => {
                              soundEngine.play('click');
                              if (!n.read) void handleMarkRead(n.id);
                              onOpenTournaments();
                            }}
                          >
                            View Tournament
                          </button>
                        )}
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </div>
    </div>
  );
};
