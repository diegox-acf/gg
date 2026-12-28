import localFont from "next/font/local";

// The brand fonts, kept in the repo so a build never has to download them.
// These are Google Fonts' own latin subsets. Each is a variable font: one file, every weight.
// Only the weights listed here are used; any other falls back to the nearest one.
// Symbols outside the latin subset (→, ≤, ●) come from the visitor's system font.

const orbitron = localFont({
  src: "./orbitron-latin.woff2",
  weight: "400 900",
  variable: "--font-orbitron",
  display: "swap",
});

const roboto = localFont({
  src: [
    { path: "./roboto-latin.woff2", weight: "400" },
    { path: "./roboto-latin.woff2", weight: "500" },
    { path: "./roboto-latin.woff2", weight: "700" },
  ],
  variable: "--font-roboto",
  display: "swap",
});

const robotoMono = localFont({
  src: [
    { path: "./roboto-mono-latin.woff2", weight: "400" },
    { path: "./roboto-mono-latin.woff2", weight: "500" },
    { path: "./roboto-mono-latin.woff2", weight: "600" },
  ],
  variable: "--font-roboto-mono",
  display: "swap",
});

/** Goes on `<html>`: defines the font variables that each app's globals.css uses. */
export const fontVariables = `${orbitron.variable} ${roboto.variable} ${robotoMono.variable}`;
