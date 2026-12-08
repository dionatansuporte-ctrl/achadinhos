import React from "react";
import ReactDOM from "react-dom/client";
import { BrowserRouter } from "react-router-dom";
import App from "./App";
import { aplicaTema, temaSalvo } from "./Theme";
import "./styles.css";

// Antes de desenhar a tela, para não piscar no tema errado.
aplicaTema(temaSalvo());

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <BrowserRouter><App /></BrowserRouter>
  </React.StrictMode>
);
