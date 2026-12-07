import { describe, expect, it } from "vitest";
import {
  PROGRESSIVE_WALL_BATCH_STEP,
  PROGRESSIVE_WALL_THRESHOLD,
  nextProgressiveLimit,
} from "./NoteCardWall";

describe("NoteCardWall progressive mounting", () => {
  it("keeps notes <= threshold fully rendered and grows in batches above threshold", () => {
    expect(PROGRESSIVE_WALL_THRESHOLD).toBe(80);
    expect(PROGRESSIVE_WALL_BATCH_STEP).toBe(60);
    expect(nextProgressiveLimit(80, 42)).toBe(42);
    expect(nextProgressiveLimit(80, 80)).toBe(80);
    expect(nextProgressiveLimit(80, 195)).toBe(140);
    expect(nextProgressiveLimit(140, 195)).toBe(195);
    expect(nextProgressiveLimit(20, 195)).toBe(140);
  });
});
