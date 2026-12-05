import React from "react";
import ReactDOM from "react-dom/client";
import "./styles.css";
import { HudView } from "./hud/HudView";
import { OverlayView } from "./overlay/OverlayView";
import { VisualStageView } from "./overlay/VisualStageView";

const params = new URLSearchParams(window.location.search);
const view = params.get("view");
const rootView =
  view === "visual" ? (
    <VisualStageView />
  ) : view === "overlay" ? (
    <OverlayView />
  ) : (
    <HudView />
  );

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>{rootView}</React.StrictMode>
);
