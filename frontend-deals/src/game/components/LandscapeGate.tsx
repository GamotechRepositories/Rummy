import React from 'react';
import { RotateCw } from 'lucide-react';
import { useRequiresLandscape } from '../hooks/useRequiresLandscape';
import { soundEngine } from '../audio/soundEngine';

export interface LandscapeGateContextType {
  simulatedLandscape: boolean;
  isFlipped: boolean;
  toggleFlip: () => void;
}

export const LandscapeGateContext = React.createContext<LandscapeGateContextType>({
  simulatedLandscape: false,
  isFlipped: false,
  toggleFlip: () => {},
});

export const useLandscapeGate = () => React.useContext(LandscapeGateContext);

interface LandscapeGateProps {
  /** When false, landscape is not required (e.g. Choose Your Rummy hub). */
  enabled: boolean;
  /** When true, children render their own integrated flip control (e.g. table HUD) */
  hideFloatingBadge?: boolean;
  children: React.ReactNode;
}

/**
 * Real-rummy style landscape wrapper: auto-rotates portrait compact devices
 * directly into landscape view without showing any blocking confirmation popup.
 */
export const LandscapeGate: React.FC<LandscapeGateProps> = ({
  enabled,
  hideFloatingBadge = false,
  children,
}) => {
  const {
    simulatedLandscape,
    isFlipped,
    toggleFlip,
  } = useRequiresLandscape(enabled);

  React.useEffect(() => {
    document.body.classList.toggle('force-landscape-screens', enabled);
    return () => document.body.classList.remove('force-landscape-screens');
  }, [enabled]);

  if (!enabled) {
    return <>{children}</>;
  }

  return (
    <LandscapeGateContext.Provider value={{ simulatedLandscape, isFlipped, toggleFlip }}>
      <div className="landscape-gate-content">
        {children}
      </div>

      {simulatedLandscape && !hideFloatingBadge && (
        <button
          type="button"
          className="simulated-flip-badge"
          onClick={(e) => {
            e.stopPropagation();
            try {
              soundEngine.play('click');
            } catch {
              // ignore audio error
            }
            toggleFlip();
          }}
          title="Flip orientation 180°"
          aria-label="Flip screen 180 degrees"
        >
          <RotateCw size={13} />
          <span>Flip 180°</span>
        </button>
      )}
    </LandscapeGateContext.Provider>
  );
};

