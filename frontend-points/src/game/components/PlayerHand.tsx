import React, { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useGameStore } from '../store/useGameStore';
import { CardView } from './CardView';
import type { GroupValidationType } from '../types/game';
import { Plus } from 'lucide-react';
import { soundEngine } from '../audio/soundEngine';
import { socketClient } from '../websocket/GameSocketClient';
import { getTableRotationDegrees, TURN_FLIGHT_MS } from '../utils/dealAnimationGeometry';

const GROUP_LABELS: Record<GroupValidationType, { title: string; color: string }> = {
  PURE_SEQUENCE: { title: 'Pure', color: '#6ee7b7' },
  IMPURE_SEQUENCE: { title: 'Run', color: '#fcd34d' },
  SET: { title: 'Set', color: '#93c5fd' },
  INVALID: { title: 'Not a group', color: '#e7b2ab' },
};

const DND_MIME = 'application/x-rummy-cards';
const DRAG_THRESHOLD_PX = 10;

// In-memory fallback if browser dataTransfer payload is restricted
let activeDragCardIds: string[] = [];

/** Visible fraction of each overlapped card. Higher = easier to grab. */
const SHOW_RATIO = 0.52;

function findDropGroupId(clientX: number, clientY: number): string | 'NEW' | null {
  const stack = document.elementsFromPoint(clientX, clientY);
  for (const el of stack) {
    if (!(el instanceof HTMLElement)) continue;
    const zone = el.closest('[data-drop-group]') as HTMLElement | null;
    if (zone?.dataset.dropGroup) {
      return zone.dataset.dropGroup as string | 'NEW';
    }
  }
  return null;
}

interface PlayerHandProps {
  arrivingCount?: number;
}

export const PlayerHand: React.FC<PlayerHandProps> = ({ arrivingCount }) => {
  const {
    groups,
    selectedCardIds,
    gameState,
    toggleSelectCard,
    moveCardsToGroup,
    dealInProgress,
    drawStage,
    advanceDrawStageToHold,
    clearDrawStage,
  } = useGameStore();

  const [dropTargetId, setDropTargetId] = useState<string | null>(null);
  const [touchDragging, setTouchDragging] = useState(false);
  const trayRef = useRef<HTMLDivElement>(null);
  const ghostRef = useRef<HTMLDivElement | null>(null);
  const suppressClickRef = useRef(false);
  const pendingFlipRef = useRef<{
    rects: Map<string, { left: number; top: number }>;
    drawnCardId: string;
  } | null>(null);
  const pointerDragRef = useRef<{
    pointerId: number;
    cardId: string;
    startX: number;
    startY: number;
    active: boolean;
    ids: string[];
  } | null>(null);

  const wildJoker = gameState?.cutJoker ?? null;
  const isDealing = arrivingCount !== undefined;
  const displayedGroups = drawStage && !isDealing ? drawStage.stagedGroups : groups;

  // One row of fans on every screen: shrink cards so groups and New group stay visible
  useLayoutEffect(() => {
    const tray = trayRef.current;
    if (!tray) return;

    const fit = () => {
      const tray = trayRef.current;
      if (!tray) return;
      const trayW = tray.clientWidth;
      if (trayW < 40) return;

      const counts = displayedGroups.map((g) => g.cards.length);
      const groupCount = Math.max(1, displayedGroups.length);
      const units = counts.map((n) => 1 + Math.max(0, n - 1) * SHOW_RATIO);
      const unitSum = units.reduce((sum, n) => sum + n, 0) || 1;

      const newZoneW = 64;
      const gaps = groupCount * 12;
      const avail = Math.max(80, trayW - newZoneW - gaps);
      const widthFit = avail / unitSum;

      const stage = tray.closest('.casino-table-stage') as HTMLElement | null;
      const stageH = stage?.clientHeight || window.innerHeight;
      const cardW = Math.min(72, widthFit, stageH * 0.125);
      const cardH = Math.round(cardW * 1.4);
      const overlap = -(cardW * (1 - SHOW_RATIO));

      tray.style.setProperty('--hand-card-w', `${Math.round(cardW)}px`);
      tray.style.setProperty('--hand-card-h', `${cardH}px`);
      tray.style.setProperty('--card-overlap', `${Math.round(overlap)}px`);
    };

    fit();
    const ro = new ResizeObserver(() => fit());
    ro.observe(tray);
    const stage = tray.closest('.casino-table-stage');
    if (stage) ro.observe(stage);
    return () => ro.disconnect();
  }, [displayedGroups]);

  const drawCardId = drawStage?.cardId ?? null;
  const drawPhase = drawStage?.phase ?? null;

  // 2-step Junglee-style draw reveal: hold briefly in right-side group, then snapshot & FLIP into target group
  useEffect(() => {
    if (!drawCardId || !drawPhase || isDealing) return;

    if (drawPhase === 'FLYING') {
      const revealMs = Math.max(0, TURN_FLIGHT_MS - 35);
      const timer = window.setTimeout(() => {
        advanceDrawStageToHold(drawCardId);
      }, revealMs);
      return () => window.clearTimeout(timer);
    }

    if (drawPhase === 'RIGHT_HOLD') {
      const holdMs = 380;
      const timer = window.setTimeout(() => {
        const tray = trayRef.current;
        if (tray) {
          const rectMap = new Map<string, { left: number; top: number }>();
          tray.querySelectorAll<HTMLElement>('[data-card-id]').forEach((slot) => {
            const cid = slot.dataset.cardId;
            if (!cid) return;
            const r = slot.getBoundingClientRect();
            rectMap.set(cid, { left: r.left, top: r.top });
          });
          pendingFlipRef.current = { rects: rectMap, drawnCardId: drawCardId };
        }
        clearDrawStage(drawCardId);
      }, holdMs);
      return () => window.clearTimeout(timer);
    }
  }, [drawCardId, drawPhase, isDealing, advanceDrawStageToHold, clearDrawStage]);

  // Glide cards via FLIP (including rotated simulated-landscape tables) when draw rearranges into target meld
  useLayoutEffect(() => {
    const pending = pendingFlipRef.current;
    const tray = trayRef.current;
    if (!pending || !tray) return;
    pendingFlipRef.current = null;

    const rotDeg = getTableRotationDegrees();
    const rad = (rotDeg * Math.PI) / 180;
    const cos = Math.cos(rad);
    const sin = Math.sin(rad);

    let drawnMovedFar = false;
    tray.querySelectorAll<HTMLElement>('[data-card-id]').forEach((slot) => {
      const cid = slot.dataset.cardId;
      if (!cid) return;
      const oldRect = pending.rects.get(cid);
      if (!oldRect) return;
      const newRect = slot.getBoundingClientRect();
      const screenDx = oldRect.left - newRect.left;
      const screenDy = oldRect.top - newRect.top;
      if (Math.abs(screenDx) < 2 && Math.abs(screenDy) < 2) return;

      const dx = rotDeg === 0 ? screenDx : screenDx * cos + screenDy * sin;
      const dy = rotDeg === 0 ? screenDy : -screenDx * sin + screenDy * cos;
      const isDrawn = cid === pending.drawnCardId;

      if (isDrawn && Math.hypot(dx, dy) >= 18) {
        drawnMovedFar = true;
      }

      if (typeof slot.animate !== 'function') return;

      if (isDrawn) {
        slot.classList.add('hand-card-slot--flipping');
        const anim = slot.animate(
          [
            { transform: `translate(${dx}px, ${dy}px) scale(1)` },
            { transform: `translate(${dx * 0.45}px, ${dy * 0.45 - 16}px) scale(1.07)`, offset: 0.48 },
            { transform: 'translate(0px, 0px) scale(1)' },
          ],
          { duration: 440, easing: 'cubic-bezier(0.22, 1, 0.36, 1)' },
        );
        const cleanup = () => slot.classList.remove('hand-card-slot--flipping');
        anim.onfinish = cleanup;
        anim.oncancel = cleanup;
      } else {
        slot.animate(
          [
            { transform: `translate(${dx}px, ${dy}px)` },
            { transform: 'translate(0px, 0px)' },
          ],
          { duration: 360, easing: 'cubic-bezier(0.22, 1, 0.36, 1)' },
        );
      }
    });

    if (drawnMovedFar) {
      soundEngine.play('group');
    }
  }, [displayedGroups]);

  const resolveDragIds = (cardId: string): string[] => {
    const selected = useGameStore.getState().selectedCardIds;
    if (selected.includes(cardId) && selected.length > 1) {
      return [...selected];
    }
    return [cardId];
  };

  const commitMove = (ids: string[], targetGroupId: string | 'NEW') => {
    if (!ids.length) return;

    if (targetGroupId !== 'NEW') {
      const currentGroups = useGameStore.getState().groups;
      const target = currentGroups.find((g) => g.id === targetGroupId);
      if (
        target &&
        ids.every((id) => target.cards.some((c) => c.instanceId === id)) &&
        ids.length === target.cards.length
      ) {
        return;
      }
    }

    soundEngine.play('group');
    moveCardsToGroup(ids, targetGroupId);
  };

  const removeGhost = () => {
    ghostRef.current?.remove();
    ghostRef.current = null;
  };

  const placeGhost = (clientX: number, clientY: number, sourceEl: HTMLElement) => {
    removeGhost();
    const ghost = sourceEl.cloneNode(true) as HTMLDivElement;
    ghost.classList.add('hand-card-ghost');
    ghost.style.width = `${sourceEl.offsetWidth}px`;
    ghost.style.height = `${sourceEl.offsetHeight}px`;
    ghost.style.left = `${clientX - sourceEl.offsetWidth / 2}px`;
    ghost.style.top = `${clientY - sourceEl.offsetHeight / 2}px`;
    document.body.appendChild(ghost);
    ghostRef.current = ghost;
  };

  const moveGhost = (clientX: number, clientY: number) => {
    const ghost = ghostRef.current;
    if (!ghost) return;
    const w = ghost.offsetWidth;
    const h = ghost.offsetHeight;
    ghost.style.left = `${clientX - w / 2}px`;
    ghost.style.top = `${clientY - h / 2}px`;
  };

  const endPointerDrag = (clientX: number, clientY: number, dropped: boolean) => {
    const drag = pointerDragRef.current;
    pointerDragRef.current = null;
    removeGhost();
    setTouchDragging(false);
    setDropTargetId(null);

    document.querySelectorAll('.rummy-card.dragging').forEach((el) => {
      el.classList.remove('dragging');
    });

    if (drag?.active && dropped) {
      const target = findDropGroupId(clientX, clientY);
      if (target) {
        commitMove(drag.ids, target);
      }
      suppressClickRef.current = true;
      window.setTimeout(() => {
        suppressClickRef.current = false;
      }, 300);
    }

    activeDragCardIds = [];
  };

  useEffect(() => {
    const onMove = (e: PointerEvent) => {
      const drag = pointerDragRef.current;
      if (!drag || e.pointerId !== drag.pointerId) return;

      const dx = e.clientX - drag.startX;
      const dy = e.clientY - drag.startY;
      const dist = Math.hypot(dx, dy);

      if (!drag.active) {
        if (dist < DRAG_THRESHOLD_PX) return;
        drag.active = true;
        setTouchDragging(true);
        activeDragCardIds = drag.ids;
        const source = document.getElementById(`card-${drag.cardId}`);
        if (source) {
          source.classList.add('dragging');
          placeGhost(e.clientX, e.clientY, source);
        }
      }

      e.preventDefault();
      moveGhost(e.clientX, e.clientY);
      const over = findDropGroupId(e.clientX, e.clientY);
      setDropTargetId(over);
    };

    const onUp = (e: PointerEvent) => {
      const drag = pointerDragRef.current;
      if (!drag || e.pointerId !== drag.pointerId) return;
      const tapped = !drag.active;
      const cardId = drag.cardId;
      endPointerDrag(e.clientX, e.clientY, drag.active);
      if (!tapped) return;
      // Pointer capture sends the click to the slot, not the card, so select here.
      suppressClickRef.current = true;
      window.setTimeout(() => {
        suppressClickRef.current = false;
      }, 350);
      soundEngine.play('select');
      useGameStore.getState().toggleSelectCard(cardId);
    };

    window.addEventListener('pointermove', onMove, { passive: false });
    window.addEventListener('pointerup', onUp);
    window.addEventListener('pointercancel', onUp);
    return () => {
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onUp);
      window.removeEventListener('pointercancel', onUp);
      removeGhost();
    };
  }, []);

  const handleCardPointerUp = (e: React.PointerEvent, cardId: string) => {
    const drag = pointerDragRef.current;
    if (!drag || drag.pointerId !== e.pointerId || drag.cardId !== cardId) return;
    const tapped = !drag.active;
    endPointerDrag(e.clientX, e.clientY, drag.active);
    if (!tapped) return;
    suppressClickRef.current = true;
    window.setTimeout(() => {
      suppressClickRef.current = false;
    }, 350);
    soundEngine.play('select');
    toggleSelectCard(cardId);
  };

  const handleCardPointerDown = (e: React.PointerEvent, cardId: string) => {
    if (e.button !== 0 && e.button !== -1) return;
    if (dealInProgress) return;

    const ids = resolveDragIds(cardId);
    pointerDragRef.current = {
      pointerId: e.pointerId,
      cardId,
      startX: e.clientX,
      startY: e.clientY,
      active: false,
      ids,
    };
    try {
      (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
    } catch {
      // ignore
    }
  };

  const handleCardDragStart = (e: React.DragEvent, cardId: string) => {
    if (dealInProgress) {
      e.preventDefault();
      return;
    }
    // Touch path uses pointer events — ignore HTML5 on touch
    if (pointerDragRef.current) {
      e.preventDefault();
      return;
    }
    const ids = resolveDragIds(cardId);
    activeDragCardIds = ids;
    const payload = JSON.stringify(ids);
    try {
      e.dataTransfer.setData(DND_MIME, payload);
      e.dataTransfer.setData('text/plain', payload);
    } catch {
      // Ignore browsers/WebViews with restricted custom MIME
    }
    e.dataTransfer.effectAllowed = 'move';
    (e.currentTarget as HTMLElement).classList.add('dragging');
  };

  const handleCardDragEnd = (e: React.DragEvent) => {
    (e.currentTarget as HTMLElement).classList.remove('dragging');
    setDropTargetId(null);
    setTimeout(() => {
      activeDragCardIds = [];
    }, 250);
  };

  const parseDragIds = (e: React.DragEvent): string[] => {
    try {
      const raw = e.dataTransfer.getData(DND_MIME) || e.dataTransfer.getData('text/plain');
      if (raw) {
        const parsed = JSON.parse(raw) as unknown;
        if (Array.isArray(parsed)) {
          const res = parsed.filter((x): x is string => typeof x === 'string');
          if (res.length > 0) return res;
        }
      }
    } catch {
      // fallback to activeDragCardIds
    }
    return activeDragCardIds.length > 0 ? [...activeDragCardIds] : [];
  };

  const allowDrop = (e: React.DragEvent, targetId: string) => {
    e.preventDefault();
    e.dataTransfer.dropEffect = 'move';
    if (dropTargetId !== targetId) {
      setDropTargetId(targetId);
    }
  };

  const handleDragLeave = (e: React.DragEvent, targetId: string) => {
    const related = e.relatedTarget as Node | null;
    const current = e.currentTarget as HTMLElement;
    if (related && current.contains(related)) return;
    if (dropTargetId === targetId) {
      setDropTargetId(null);
    }
  };

  const handleDropOnGroup = (e: React.DragEvent, targetGroupId: string | 'NEW') => {
    e.preventDefault();
    e.stopPropagation();
    const ids = parseDragIds(e);
    setDropTargetId(null);
    activeDragCardIds = [];
    commitMove(ids, targetGroupId);
  };

  const arrivedCardIds = useMemo(() => {
    if (arrivingCount === undefined) return null;
    const count = Math.max(0, arrivingCount);
    return new Set((gameState?.hand ?? []).slice(0, count).map((c) => c.instanceId));
  }, [arrivingCount, gameState?.hand]);

  const totalCards = displayedGroups.reduce((n, g) => n + g.cards.length, 0);
  const lastKnownHand = useGameStore((state) => state.lastKnownHand);
  const viewerDropped =
    gameState?.viewerStatus === 'DROPPED' && (gameState.gameStatus === 'IN_PROGRESS' || gameState.gameStatus === 'SHOWDOWN');
  const laidCount = Math.max(totalCards, lastKnownHand.length);

  if (viewerDropped) {
    const faceDownCount = laidCount > 0 ? laidCount : 13;
    return (
      <div className="player-hand player-hand--dropped">
        <div className="player-hand-tray" id="seat-self">
          <div className="dropped-hand">
            <div className="dropped-hand-label">Cards laid down</div>
            <div className="dropped-hand-row" aria-label={`${faceDownCount} cards laid face down`}>
              {Array.from({ length: faceDownCount }, (_, i) => (
                <div key={i} className="rummy-card-back dropped-hand-card" />
              ))}
            </div>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className={`player-hand${touchDragging ? ' is-touch-dragging' : ''}`}>
      <div className="player-hand-tray" id="seat-self" ref={trayRef}>
        {totalCards === 0 && !isDealing && (
          <div className="player-hand-empty">Your cards will appear here after the deal.</div>
        )}

        {displayedGroups.map((group, groupIdx) => {
          const label = GROUP_LABELS[group.groupType] ?? GROUP_LABELS.INVALID;
          const isOver = dropTargetId === group.id;

          const visibleCards = arrivedCardIds
            ? group.cards.filter((c) => arrivedCardIds.has(c.instanceId))
            : group.cards;
          const allInThisGroup =
            selectedCardIds.length > 0 &&
            selectedCardIds.every((id) => group.cards.some((c) => c.instanceId === id));
          const canAddHere =
            selectedCardIds.length > 0 && !isDealing && !dealInProgress && !allInThisGroup;

          // During dealing, only show the first group until secondary groups receive cards
          if (isDealing && groupIdx > 0 && visibleCards.length === 0) {
            return null;
          }

          return (
            <div
              key={group.id}
              data-drop-group={group.id}
              className={`hand-group${isOver ? ' drop-over' : ''} hand-group--${group.groupType.toLowerCase()}`}
              onDragOver={(e) => allowDrop(e, group.id)}
              onDragEnter={(e) => allowDrop(e, group.id)}
              onDragLeave={(e) => handleDragLeave(e, group.id)}
              onDrop={(e) => handleDropOnGroup(e, group.id)}
            >
              <div
                className="hand-group-label"
                style={{
                  color: label.color,
                  cursor: canAddHere ? 'pointer' : 'default',
                }}
                onClick={(e) => {
                  if (canAddHere) {
                    e.stopPropagation();
                    soundEngine.play('group');
                    moveCardsToGroup(selectedCardIds, group.id);
                  }
                }}
                title={
                  canAddHere
                    ? `Move ${selectedCardIds.length} selected card${selectedCardIds.length > 1 ? 's' : ''} into this group`
                    : label.title
                }
              >
                <span>{label.title}</span>
                <span className="hand-group-count">{visibleCards.length}</span>
              </div>
              <div
                className="hand-group-cards"
                style={{
                  minHeight: 'var(--hand-card-h, 72px)',
                  minWidth: visibleCards.length === 0 ? 'var(--hand-card-w, 48px)' : undefined,
                }}
              >
                {canAddHere && (
                  <button
                    type="button"
                    className="hand-group-add-btn"
                    onPointerDown={(e) => e.stopPropagation()}
                    onClick={(e) => {
                      e.stopPropagation();
                      soundEngine.play('group');
                      moveCardsToGroup(selectedCardIds, group.id);
                    }}
                    title={`Add ${selectedCardIds.length} selected card${selectedCardIds.length > 1 ? 's' : ''} to ${label.title} (${visibleCards.length})`}
                    aria-label={`Add selected cards to ${label.title} group`}
                  >
                    <Plus size={12} strokeWidth={3} />
                    <span>Add</span>
                  </button>
                )}
                {visibleCards.length === 0 && isDealing && (
                  <div
                    className="hand-card-slot hand-card-slot--empty-slot"
                    style={{
                      width: 'var(--hand-card-w, 48px)',
                      height: 'var(--hand-card-h, 72px)',
                      border: '1px dashed rgba(243, 239, 230, 0.22)',
                      borderRadius: 'calc(var(--hand-card-w, 48px) * 0.12)',
                      boxSizing: 'border-box',
                      opacity: 0.6,
                    }}
                  />
                )}
                {visibleCards.map((card, idx) => {
                  const isFlyingDrawn = drawStage?.phase === 'FLYING' && drawStage.cardId === card.instanceId;
                  const isJustLanded = drawStage?.phase === 'RIGHT_HOLD' && drawStage.cardId === card.instanceId;
                  return (
                    <div
                      key={card.instanceId}
                      data-card-id={card.instanceId}
                      className={[
                        'hand-card-slot',
                        isDealing ? 'deal-arrive-card' : '',
                        isFlyingDrawn ? 'hand-card-slot--hidden-flight' : '',
                        isJustLanded ? 'hand-card-slot--just-landed' : '',
                      ].filter(Boolean).join(' ')}
                      style={{ marginLeft: idx === 0 ? 0 : 'var(--card-overlap)' }}
                      onPointerDown={(e) => handleCardPointerDown(e, card.instanceId)}
                      onPointerUp={(e) => handleCardPointerUp(e, card.instanceId)}
                    >
                    <CardView
                      card={card}
                      wildJoker={wildJoker}
                      isSelected={selectedCardIds.includes(card.instanceId)}
                      isDraggable={!dealInProgress}
                      onDragStart={(e) => handleCardDragStart(e, card.instanceId)}
                      onDragEnd={handleCardDragEnd}
                      onClick={() => {
                        if (suppressClickRef.current || dealInProgress) return;
                        soundEngine.play('select');
                        toggleSelectCard(card.instanceId);
                      }}
                      onDoubleClick={() => {
                        const { gameState: gs } = useGameStore.getState();
                        if (!gs?.isMyTurn) return;
                        const phase = String(gs.turnPhase || '');
                        if (phase !== 'DISCARD' && phase !== 'AWAITING_DISCARD') return;
                        const forbiddenId =
                          (gs.isDrawnFromDiscard && gs.drawnCardInstanceId)
                            ? gs.drawnCardInstanceId
                            : null;
                        if (forbiddenId && card.instanceId === forbiddenId) {
                          soundEngine.play('error');
                          useGameStore.getState().setErrorMessage('Cannot discard the card you just picked from the open discard pile');
                          return;
                        }
                        soundEngine.play('throw');
                        useGameStore.getState().clearSelection();
                        socketClient.discard(card.instanceId);
                      }}
                    />
                    </div>
                  );
                })}
              </div>
            </div>
          );
        })}

        {totalCards > 0 && (
          <div
            id="btn-hand-new-group"
            data-drop-group="NEW"
            className={`hand-new-group-zone${dropTargetId === 'NEW' ? ' drop-over' : ''}${selectedCardIds.length > 0 ? ' has-selection' : ''}`}
            onClick={() => {
              if (selectedCardIds.length > 0) {
                soundEngine.play('group');
                moveCardsToGroup(selectedCardIds, 'NEW');
              }
            }}
            onDragOver={(e) => allowDrop(e, 'NEW')}
            onDragEnter={(e) => allowDrop(e, 'NEW')}
            onDragLeave={(e) => handleDragLeave(e, 'NEW')}
            onDrop={(e) => handleDropOnGroup(e, 'NEW')}
            role="button"
            tabIndex={0}
            title={
              selectedCardIds.length > 0
                ? `Move ${selectedCardIds.length} selected card${selectedCardIds.length > 1 ? 's' : ''} to new group`
                : 'Drag cards or select cards and click here to create a new group'
            }
          >
            <Plus size={18} />
            <span>New group</span>
          </div>
        )}
      </div>
    </div>
  );
};
