import React from "react";
import ReactDOM from "react-dom/client";
import "./styles.css";
import { HudView } from "./hud/HudView";
import { ImageCanvasView } from "./overlay/ImageCanvasView";
import { NotesWindowView } from "./overlay/NotesWindowView";
import { OverlayView } from "./overlay/OverlayView";
import { VisualStageView } from "./overlay/VisualStageView";
import { WebAppView } from "./overlay/WebAppView";

const params = new URLSearchParams(window.location.search);
const view = params.get("view");
const rootView =
  view === "notes-window" ? (
    <NotesWindowView />
  ) : view === "web-app" ? (
    <WebAppView />
  ) : view === "image-canvas" ? (
    <ImageCanvasView />
  ) : view === "visual" ? (
    <VisualStageView />
  ) : view === "overlay" ? (
    <OverlayView />
  ) : (
    <HudView />
  );

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>{rootView}</React.StrictMode>
);
