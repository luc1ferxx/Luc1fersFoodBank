import type { KeyboardEvent } from "react";

/**
 * For the buttons of a stepper, which keep the keyboard focus while their command runs: a held Enter
 * repeats the press, so without this one long press adds another portion after every answer.
 */
export const ignoreHeldEnter = (event: KeyboardEvent) => {
  if (event.repeat && event.key === "Enter") {
    event.preventDefault();
  }
};
