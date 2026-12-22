import { Suspense, lazy, useState } from "react";
import "./App.css";
import { ErrorBoundary } from "./components/ErrorBoundary";
import type { OperationsTab } from "./components/OperationsPanel";
import { ServerSignalsProvider } from "./components/ServerSignalsProvider";
import { TopBar } from "./components/TopBar";
import { WorkspaceSwitcher } from "./components/WorkspaceSwitcher";
import { type MenuBrowser, useMenu } from "./hooks/useMenu";
import { type Session, useSession } from "./hooks/useSession";
import { ignoreStrayClick } from "./lib/strayClick";
import {
  WORKSPACE_LABELS,
  type Workspace,
  availableWorkspaces,
  defaultWorkspace,
} from "./lib/workspaces";
import { OrderingPage } from "./pages/OrderingPage";

/**
 * The staff consoles are lazy: Vite emits each as its own chunk, fetched the first time
 * its workspace is shown, so a customer or guest downloads only the ordering page (the
 * default workspace, imported eagerly above) and the shared code.
 */
const MerchantConsole = lazy(() =>
  import("./pages/MerchantConsole").then((m) => ({ default: m.MerchantConsole })),
);
const RiderConsole = lazy(() =>
  import("./pages/RiderConsole").then((m) => ({ default: m.RiderConsole })),
);
const AdminConsole = lazy(() =>
  import("./pages/AdminConsole").then((m) => ({ default: m.AdminConsole })),
);

/**
 * Workspaces that stay mounted, hidden, once opened: the ordering page and the admin
 * console hold the Idempotency-Keys of failed checkouts, cancels, and status changes
 * (and half-filled forms), which a retry after switching away and back must reuse.
 * The merchant and rider consoles hold no keys (their commands are idempotent by
 * state) and poll, so they unmount when hidden and read afresh when shown again.
 */
const KEPT_MOUNTED: ReadonlySet<Workspace> = new Set<Workspace>(["order", "admin"]);

interface WorkspacesProps {
  session: Session;
  menu: MenuBrowser;
  searchValue: string;
  onSearchChange: (value: string) => void;
  activePanel: OperationsTab;
  onPanelChange: (panel: OperationsTab) => void;
}

/**
 * The workspace switcher and the workspaces of one signed-in user (or the guest).
 * App keys it by the user, and the user is null in between two sign-ins of this tab, so
 * the workspace choice and all session-scoped state start fresh on every login, logout,
 * or session expiry, even when the same user signs in again, and when the tab finds that
 * another tab signed in as someone else (useSession). That includes the user's one
 * change-signal stream (ServerSignalsProvider): a workspace switch keeps it, a logout or
 * an expiry closes it, and a guest gets none.
 */
function Workspaces({ session, menu, ...ordering }: WorkspacesProps) {
  const { user } = session;
  const workspaces = availableWorkspaces(user);
  const [chosen, setChosen] = useState<Workspace | null>(null);
  const [opened, setOpened] = useState<readonly Workspace[]>([]);
  const active =
    chosen !== null && workspaces.includes(chosen) ? chosen : defaultWorkspace(workspaces);
  const mounted = workspaces.filter(
    (workspace) =>
      workspace === active || (KEPT_MOUNTED.has(workspace) && opened.includes(workspace)),
  );

  const switchTo = (next: Workspace) => {
    setOpened((current) => [...new Set([...current, active, next])]);
    setChosen(next);
  };

  const content = (workspace: Workspace) => {
    switch (workspace) {
      case "order":
        return (
          <OrderingPage session={session} menu={menu} active={active === "order"} {...ordering} />
        );
      case "merchant":
        return user ? <MerchantConsole user={user} /> : null;
      case "rider":
        return user ? <RiderConsole user={user} /> : null;
      case "admin":
        return user ? <AdminConsole menu={menu} /> : null;
    }
  };

  // One Suspense boundary per workspace, inside its error boundary (a chunk that fails
  // to load lands there): a console's chunk still loading shows its own loading row and
  // never suspends, and so hides, a kept-mounted workspace next to it.
  return (
    <ServerSignalsProvider signedIn={user !== null}>
      <WorkspaceSwitcher workspaces={workspaces} active={active} onChange={switchTo} />
      {mounted.map((workspace) => (
        <div key={workspace} hidden={workspace !== active}>
          <ErrorBoundary label={WORKSPACE_LABELS[workspace]}>
            <Suspense
              fallback={
                <div className="loading-row">
                  Loading {WORKSPACE_LABELS[workspace].toLowerCase()}...
                </div>
              }
            >
              {content(workspace)}
            </Suspense>
          </ErrorBoundary>
        </div>
      ))}
    </ServerSignalsProvider>
  );
}

function App() {
  const session = useSession();
  const menu = useMenu();
  const [searchValue, setSearchValue] = useState("");
  const [activePanel, setActivePanel] = useState<OperationsTab>("cart");

  return (
    <div className="app-shell" onClickCapture={ignoreStrayClick}>
      <TopBar
        user={session.user}
        status={session.status}
        error={session.error}
        onLogout={session.logout}
      />
      <Workspaces
        key={session.user?.email ?? "guest"}
        session={session}
        menu={menu}
        searchValue={searchValue}
        onSearchChange={setSearchValue}
        activePanel={activePanel}
        onPanelChange={setActivePanel}
      />
    </div>
  );
}

export default App;
