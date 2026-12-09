import React, { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useGameStore } from '../store/useGameStore';
import { CardView } from './CardView';
import { Plus } from 'lucide-react';
import { soundEngine } from '../audio/soundEngine';
import { getTableRotationDegrees, TURN_FLIGHT_MS } from '../utils/dealAnimationGeometry';
import { computeHandCardMetrics } from '../utils/handCardLayout';

const DND_MIME = 'application/x-rummy-cards';
const DRAG_THRESHOLD_PX = 10;

// In-memory fallback if browser dataTransfer payload is restricted
let activeDragCardIds: string[] = [];

interface DropTarget {
  groupId: string | 'NEW';
  insertIndex?: number;
}

function findDropTarget(clientX: number, clientY: number, dragIds: string[]): DropTarget | null {
  const stack = document.elementsFromPoint(clientX, clientY);
  let zone: HTMLElement | null = null;
  for (const el of stack) {
    if (!(el instanceof HTMLElement)) continue;
    const match = el.closest('[data-drop-group]') as HTMLElement | null;
    if (match?.dataset.dropGroup) {
      zone = match;
      break;
    }
  }
  if (!zone?.dataset.dropGroup) return null;

  const groupId = zone.dataset.dropGroup as string | 'NEW';
  if (groupId === 'NEW') {
    return { groupId: 'NEW' };
  }

  const allSlots = Array.from(zone.querySelectorAll<HTMLElement>('.hand-card-slot[data-card-id]'));
  if (allSlots.length === 0) {
    return { groupId, insertIndex: 0 };
  }

  const dragSet = new Set(dragIds);
  const remainingSlots = allSlots.filter((s) => !dragSet.has(s.dataset.cardId || ''));
  if (remainingSlots.length === 0) {
    return { groupId, insertIndex: 0 };
  }

  // Locate hovered non-dragged slot inside this group
  let hoveredSlot: HTMLElement | null = null;
  for (const el of stack) {
    if (!(el instanceof HTMLElement)) continue;
    const slot = el.closest('.hand-card-slot[data-card-id]') as HTMLElement | null;
    if (slot && zone.contains(slot)) {
      const cid = slot.dataset.cardId || '';
      if (!dragSet.has(cid)) {
        hoveredSlot = slot;
        break;
      }
      // Cursor is directly over the dragged card slot itself; check underlying slots next
    }
  }

  const dragOrigIdx =
    dragIds.length === 1 ? allSlots.findIndex((s) => s.dataset.cardId === dragIds[0]) : -1;

  // Single-card intra-group swap/shift: dropping directly onto another card in the same group
  // places the dragged card at that hovered card's slot position.
  if (dragOrigIdx >= 0 && hoveredSlot) {
    const hoveredOrigIdx = allSlots.indexOf(hoveredSlot);
    const hoveredRemIdx = remainingSlots.indexOf(hoveredSlot);
    if (hoveredOrigIdx >= 0 && hoveredRemIdx >= 0 && hoveredOrigIdx !== dragOrigIdx) {
      return {
        groupId,
        insertIndex: dragOrigIdx < hoveredOrigIdx ? hoveredRemIdx + 1 : hoveredRemIdx,
      };
    }
  }

  const rotDeg = getTableRotationDegrees();
  const rad = (rotDeg * Math.PI) / 180;
  const cos = Math.cos(rad);
  const sin = Math.sin(rad);
  const projectAxis = (x: number, y: number) => (rotDeg === 0 ? x : x * cos + y * sin);
  const cursorAxis = projectAxis(clientX, clientY);

  let insertIndex = 0;
  for (const slot of remainingSlots) {
    const r = slot.getBoundingClientRect();
    const centerAxis = projectAxis(r.left + r.width / 2, r.top + r.height / 2);
    if (centerAxis < cursorAxis) {
      insertIndex++;
    }
  }

  return { groupId, insertIndex };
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

  const [dropTarget, setDropTarget] = useState<DropTarget | null>(null);
  const [draggingIds, setDraggingIds] = useState<string[]>([]);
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
  const isRummy21 = Boolean(
    gameState?.rulesetId?.includes('21') || gameState?.rulesetId === 'RUMMY_21',
  );
  const isDealing = arrivingCount !== undefined;
  const displayedGroups = drawStage && !isDealing ? drawStage.stagedGroups : groups;

  // One row of fans on every screen: shrink cards cleanly to fit all groups
  useLayoutEffect(() => {
    const tray = trayRef.current;
    if (!tray) return;

    const fit = () => {
      const tray = trayRef.current;
      if (!tray) return;
      const trayW = tray.clientWidth;
      if (trayW < 40) return;

      const counts = displayedGroups.map((g) => g.cards.length);
      const totalCards = counts.reduce((sum, n) => sum + n, 0);
      const stage = tray.closest('.casino-table-stage') as HTMLElement | null;
      const stageH = stage?.clientHeight || window.innerHeight;
      const { cardW, cardH, overlap, gapPx } = computeHandCardMetrics({
        trayWidth: trayW,
        stageHeight: stageH,
        groupLengths: counts,
        is21Card: isRummy21 || totalCards > 15,
      });

      tray.style.setProperty('--hand-card-w', `${Math.round(cardW)}px`);
      tray.style.setProperty('--hand-card-h', `${cardH}px`);
      tray.style.setProperty('--card-overlap', `${Math.round(overlap)}px`);
      tray.style.setProperty('--hand-group-gap', `${gapPx}px`);
    };

    fit();
    const ro = new ResizeObserver(() => fit());
    ro.observe(tray);
    const stage = tray.closest('.casino-table-stage');
    if (stage) ro.observe(stage);
    return () => ro.disconnect();
  }, [displayedGroups, isRummy21]);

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

  const commitMove = (ids: string[], targetGroupId: string | 'NEW', insertIndex?: number) => {
    if (!ids.length) return;

    if (targetGroupId !== 'NEW') {
      const currentGroups = useGameStore.getState().groups;
      const target = currentGroups.find((g) => g.id === targetGroupId);
      if (target) {
        const idsSet = new Set(ids);
        if (ids.every((id) => target.cards.some((c) => c.instanceId === id))) {
          if (ids.length === target.cards.length) {
            return;
          }
          const rem = target.cards.filter((c) => !idsSet.has(c.instanceId));
          const moving = target.cards.filter((c) => idsSet.has(c.instanceId));
          const clampedIdx =
            typeof insertIndex === 'number' && Number.isFinite(insertIndex)
              ? Math.max(0, Math.min(Math.round(insertIndex), rem.length))
              : rem.length;
          const next = [...rem.slice(0, clampedIdx), ...moving, ...rem.slice(clampedIdx)];
          if (next.every((c, idx) => c.instanceId === target.cards[idx].instanceId)) {
            return;
          }
        }
      }
    }

    const tray = trayRef.current;
    if (tray) {
      const rectMap = new Map<string, { left: number; top: number }>();
      tray.querySelectorAll<HTMLElement>('[data-card-id]').forEach((slot) => {
        const cid = slot.dataset.cardId;
        if (!cid) return;
        const r = slot.getBoundingClientRect();
        rectMap.set(cid, { left: r.left, top: r.top });
      });
      pendingFlipRef.current = { rects: rectMap, drawnCardId: '' };
    }

    soundEngine.play('group');
    moveCardsToGroup(ids, targetGroupId, insertIndex);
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
    setDraggingIds([]);
    setDropTarget(null);

    document.querySelectorAll('.rummy-card.dragging').forEach((el) => {
      el.classList.remove('dragging');
    });

    if (drag?.active && dropped) {
      const target = findDropTarget(clientX, clientY, drag.ids);
      if (target) {
        commitMove(drag.ids, target.groupId, target.insertIndex);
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
        setDraggingIds(drag.ids);
        activeDragCardIds = drag.ids;
        const source = document.getElementById(`card-${drag.cardId}`);
        if (source) {
          source.classList.add('dragging');
          placeGhost(e.clientX, e.clientY, source);
        }
      }

      e.preventDefault();
      moveGhost(e.clientX, e.clientY);
      const over = findDropTarget(e.clientX, e.clientY, drag.ids);
      setDropTarget(over);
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

    const onCancel = (e: PointerEvent) => {
      const drag = pointerDragRef.current;
      if (!drag || e.pointerId !== drag.pointerId) return;
      endPointerDrag(e.clientX, e.clientY, false);
    };

    window.addEventListener('pointermove', onMove, { passive: false });
    window.addEventListener('pointerup', onUp);
    window.addEventListener('pointercancel', onCancel);
    return () => {
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onUp);
      window.removeEventListener('pointercancel', onCancel);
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
    setDraggingIds(ids);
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
    setDropTarget(null);
    setDraggingIds([]);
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
    const ids = parseDragIds(e);
    const resolved = findDropTarget(e.clientX, e.clientY, ids);
    setDropTarget(resolved ?? { groupId: targetId });
  };

  const handleDragLeave = (e: React.DragEvent, targetId: string) => {
    const related = e.relatedTarget as Node | null;
    const current = e.currentTarget as HTMLElement;
    if (related && current.contains(related)) return;
    if (dropTarget?.groupId === targetId) {
      setDropTarget(null);
    }
  };

  const handleDropOnGroup = (e: React.DragEvent, targetGroupId: string) => {
    e.preventDefault();
    e.stopPropagation();
    const ids = parseDragIds(e);
    const resolved = findDropTarget(e.clientX, e.clientY, ids);
    setDropTarget(null);
    setDraggingIds([]);
    activeDragCardIds = [];
    commitMove(
      ids,
      targetGroupId,
      resolved?.groupId === targetGroupId ? resolved.insertIndex : undefined,
    );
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
            <div className="dropped-hand-label">
              {gameState?.viewerWrongShow ? 'Wrong show — waiting for hand to finish' : 'Cards laid down'}
            </div>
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
          const isOver = dropTarget?.groupId === group.id;

          const visibleCards = arrivedCardIds
            ? group.cards.filter((c) => arrivedCardIds.has(c.instanceId))
            : group.cards;
          const nonDraggedIds = visibleCards
            .filter((c) => !draggingIds.includes(c.instanceId))
            .map((c) => c.instanceId);
          const dropBeforeCardId =
            isOver && dropTarget?.insertIndex !== undefined && dropTarget.insertIndex < nonDraggedIds.length
              ? nonDraggedIds[dropTarget.insertIndex]
              : null;
          const dropAfterCardId =
            isOver &&
            dropTarget?.insertIndex !== undefined &&
            dropTarget.insertIndex >= nonDraggedIds.length &&
            nonDraggedIds.length > 0
              ? nonDraggedIds[nonDraggedIds.length - 1]
              : null;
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
                    title={`Add ${selectedCardIds.length} selected card${selectedCardIds.length > 1 ? 's' : ''} to this group (${visibleCards.length})`}
                    aria-label="Add selected cards to this group"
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
                  const isNewDrawn = Boolean(
                    !isDealing &&
                      gameState?.isMyTurn &&
                      (gameState?.turnPhase === 'AWAITING_DISCARD' || gameState?.turnPhase === 'DISCARD') &&
                      gameState?.drawnCardInstanceId === card.instanceId,
                  );
                  const isDropBefore = dropBeforeCardId === card.instanceId;
                  const isDropAfter = dropAfterCardId === card.instanceId;
                  return (
                    <div
                      key={card.instanceId}
                      data-card-id={card.instanceId}
                      className={[
                        'hand-card-slot',
                        isDealing ? 'deal-arrive-card' : '',
                        isFlyingDrawn ? 'hand-card-slot--hidden-flight' : '',
                        isJustLanded ? 'hand-card-slot--just-landed' : '',
                        isDropBefore ? 'hand-card-slot--drop-before' : '',
                        isDropAfter ? 'hand-card-slot--drop-after' : '',
                      ].filter(Boolean).join(' ')}
                      style={{ marginLeft: idx === 0 ? 0 : 'var(--card-overlap)' }}
                      onPointerDown={(e) => handleCardPointerDown(e, card.instanceId)}
                      onPointerUp={(e) => handleCardPointerUp(e, card.instanceId)}
                    >
                    <CardView
                      card={card}
                      wildJoker={wildJoker}
                      isSelected={selectedCardIds.includes(card.instanceId)}
                      isNew={isNewDrawn}
                      isDraggable={!dealInProgress}
                      onDragStart={(e) => handleCardDragStart(e, card.instanceId)}
                      onDragEnd={handleCardDragEnd}
                      onClick={() => {
                        if (suppressClickRef.current || dealInProgress) return;
                        soundEngine.play('select');
                        toggleSelectCard(card.instanceId);
                      }}
                    />
                    </div>
                  );
                })}
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
};
