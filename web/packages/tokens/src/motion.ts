// SPDX-License-Identifier: Apache-2.0
/**
 * Tokens de mouvement pour motion/react (les équivalents CSS sont dans tokens.css).
 * 120–180 ms ease-out pour les micro-interactions, ressorts pour les panneaux.
 * prefers-reduced-motion : envelopper l'app dans <MotionConfig reducedMotion="user">.
 */
export const duration = {
  fast: 0.12,
  base: 0.15,
  slow: 0.18,
} as const;

/** Équivalent JS de --ease-out. */
export const easeOut = [0.22, 1, 0.36, 1] as const;

/** Panneaux latéraux (Agents ⌘J, détails) : ressort amorti, sans rebond visible. */
export const panelSpring = { type: 'spring', stiffness: 420, damping: 40, mass: 0.9 } as const;

/** Popovers / palette ⌘K : ressort court. */
export const popSpring = { type: 'spring', stiffness: 520, damping: 38, mass: 0.7 } as const;
