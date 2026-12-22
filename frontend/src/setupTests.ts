import "@testing-library/jest-dom/vitest";
import { cleanup, configure } from "@testing-library/react";
import { afterEach, beforeEach } from "vitest";
import { installFakeEventSource } from "./test/fakeEventSource";

// The first test that opens a console loads its chunk, which takes over a second (the default) on a busy machine.
configure({ asyncUtilTimeout: 4000 });

// jsdom has no EventSource. Each test gets the fake, whose streams stay CONNECTING (so
// every screen polls at its own interval) until the test opens one.
beforeEach(() => {
  installFakeEventSource();
});

// Vitest runs without globals, so Testing Library cannot register its own cleanup.
afterEach(() => {
  cleanup();
});
