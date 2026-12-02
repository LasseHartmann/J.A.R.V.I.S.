export type HudThemeKey = "JARVIS_AMBER" | "ARC_FROST" | "OBSIDIAN_MONO";

export interface StarkFinish {
  key: HudThemeKey;
  label: string;
  primary: string;
  secondary: string;
  accent: string;
  rgbPrimary: [number, number, number];
  rgbSecondary: [number, number, number];
  rgbAccent: [number, number, number];
}

export const STARK_FINISHES: Record<HudThemeKey, StarkFinish> = {
  JARVIS_AMBER: {
    key: "JARVIS_AMBER",
    label: "Amber",
    primary: "#F0B44C",
    secondary: "#C87D20",
    accent: "#FFF3D6",
    rgbPrimary: [240, 180, 76],
    rgbSecondary: [200, 125, 32],
    rgbAccent: [255, 243, 214],
  },
  ARC_FROST: {
    key: "ARC_FROST",
    label: "Frost",
    primary: "#7DD3FC",
    secondary: "#38BDF8",
    accent: "#F0F9FF",
    rgbPrimary: [125, 211, 252],
    rgbSecondary: [56, 189, 248],
    rgbAccent: [240, 249, 255],
  },
  OBSIDIAN_MONO: {
    key: "OBSIDIAN_MONO",
    label: "Mono",
    primary: "#F4F4F5",
    secondary: "#A1A1AA",
    accent: "#FFFFFF",
    rgbPrimary: [244, 244, 245],
    rgbSecondary: [161, 161, 170],
    rgbAccent: [255, 255, 255],
  },
};

export function resolveFinish(raw?: string): StarkFinish {
  if (raw === "ARC_FROST" || raw === "STARK_FROST" || raw === "ARC_CYAN") {
    return STARK_FINISHES.ARC_FROST;
  }
  if (raw === "OBSIDIAN_MONO" || raw === "STEALTH_BLUE") {
    return STARK_FINISHES.OBSIDIAN_MONO;
  }
  return STARK_FINISHES.JARVIS_AMBER;
}
