import React from "react";
import ReactDOM from "react-dom/client";
import "./styles.css";
import { HudView } from "./hud/HudView";
import { OverlayView } from "./overlay/OverlayView";

const params = new URLSearchParams(window.location.search);
const isOverlay = params.get("view") === "overlay";

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>{isOverlay ? <OverlayView /> : <HudView />}</React.StrictMode>
);
