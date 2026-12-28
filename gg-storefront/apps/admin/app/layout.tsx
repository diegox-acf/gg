import type { Metadata } from "next";
import { fontVariables } from "@gg/ui/fonts";
import "./globals.css";

export const metadata: Metadata = {
  title: "GG Gaming — Admin Console",
  description: "Operations console for GG Gaming.",
};

export default function RootLayout({
  children,
}: {
  children: React.ReactNode;
}) {
  return (
    <html
      lang="en"
      className={fontVariables}
      suppressHydrationWarning
    >
      <body className="min-h-screen antialiased">{children}</body>
    </html>
  );
}
