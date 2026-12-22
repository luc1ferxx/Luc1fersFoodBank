import { render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { Alert } from "./components/Alert";
import { installFakeBackend } from "./test/fakeBackend";
import { renderApp } from "./test/helpers";

/** The labels of the pressed buttons in `group`. */
const pressed = (group: HTMLElement) =>
  within(group)
    .getAllByRole("button", { pressed: true })
    .map((button) => button.textContent);

describe("Alert", () => {
  it("puts a notice into a status region that was in the page before it", () => {
    const { rerender } = render(
      <>
        <Alert tone="success">{""}</Alert>
        <Alert tone="danger">{""}</Alert>
      </>,
    );
    const region = screen.getByRole("status");
    expect(region).toBeEmptyDOMElement();
    // An alert is announced as it appears, so it still comes with its text.
    expect(screen.queryByRole("alert")).toBeNull();

    rerender(
      <>
        <Alert tone="success">Order #1 accepted.</Alert>
        <Alert tone="danger">{""}</Alert>
      </>,
    );
    expect(screen.getByRole("status")).toBe(region);
    expect(region).toHaveTextContent("Order #1 accepted.");
  });
});

describe("switch buttons", () => {
  it("mark the shown sign-in form and customer panel as pressed", async () => {
    installFakeBackend();
    const user = renderApp();

    const forms = await screen.findByRole("group", { name: "Authentication forms" });
    expect(pressed(forms)).toEqual(["Login"]);
    await user.click(within(forms).getByRole("button", { name: "Signup" }));
    expect(pressed(forms)).toEqual(["Signup"]);

    const panels = screen.getByRole("group", { name: "Customer operations" });
    expect(pressed(panels)).toEqual(["Cart (0)"]);
    await user.click(within(panels).getByRole("button", { name: "Orders" }));
    expect(pressed(panels)).toEqual(["Orders"]);
  });

  it("mark the chosen restaurant as pressed in a named group", async () => {
    installFakeBackend();
    const user = renderApp();

    const restaurants = await screen.findByRole("group", { name: "Restaurants" });
    await user.click(within(restaurants).getByRole("button", { name: /Noodle Nook/ }));
    expect(within(restaurants).getByRole("button", { pressed: true })).toHaveTextContent(
      "Noodle Nook",
    );
  });
});
