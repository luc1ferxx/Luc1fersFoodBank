import type { MouseEvent } from "react";

/** The click that a double or triple click started with, if it hit a button. */
let first: { button: Element; label: string | null; x: number; y: number } | undefined;

/**
 * A click can put another button under the pointer: "Add to cart" turns into a stepper, a removed cart line makes
 * room for the next one, a dialog opens. The later clicks of a double or triple click count only on the button that
 * the first one hit, and the second one only while that button keeps its aria-label ("Add to cart" becomes the "+").
 */
export const ignoreStrayClick = (event: MouseEvent) => {
  const button = event.target instanceof Element ? event.target.closest("button") : null;
  const label = button?.getAttribute("aria-label") ?? null;
  const { detail, clientX: x, clientY: y } = event;
  // A click on a disabled button sends no event: `first` is then an older click, elsewhere on the page.
  if (detail < 2 || !first || Math.hypot(x - first.x, y - first.y) > 20) {
    first = button ? { button, label, x, y } : undefined;
  } else if (button && (button !== first.button || (detail === 2 && label !== first.label))) {
    // A submit button would submit its form all the same.
    event.preventDefault();
    event.stopPropagation();
  }
};
