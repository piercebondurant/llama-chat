// A QR code drawn in the window: Settings → Agents shows this computer's address as one, for the phone to scan.

import { encode } from "uqr";

/** Draws [text] as a QR code in [canvas]: dark on white whatever the theme (a camera needs the contrast). */
export function drawQr(canvas: HTMLCanvasElement, text: string) {
  const { data, size } = encode(text, { ecc: "M", border: 4 });
  // whole pixels per square, about 200 across, twice as fine for screens that zoom
  const scale = Math.max(3, Math.floor(200 / size)) * 2;
  canvas.width = canvas.height = size * scale;
  canvas.style.width = `${(size * scale) / 2}px`;
  const g = canvas.getContext("2d")!;
  g.fillStyle = "#fff";
  g.fillRect(0, 0, canvas.width, canvas.height);
  g.fillStyle = "#000";
  data.forEach((row, y) => row.forEach((dark, x) => dark && g.fillRect(x * scale, y * scale, scale, scale)));
}
