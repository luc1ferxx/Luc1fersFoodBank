import type { MouseEvent } from "react";

let firstClickOn: string | null | undefined;

/**
 * For buttons that a click moves: "Add to cart" turns into a stepper and back, and a removed cart line makes room
 * for the next one. The second click of a double click counts only on the button that its first one hit.
 */
export const ignoreStrayClick = (event: MouseEvent) => {
  const button = event.target instanceof Element ? event.target.closest("button") : null;
  const name = button?.getAttribute("aria-label") ?? button?.textContent;
  if (event.detail !== 2) {
    firstClickOn = name;
  } else if (name !== firstClickOn) {
    event.stopPropagation();
  }
};
