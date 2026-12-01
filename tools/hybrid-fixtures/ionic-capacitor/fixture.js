import "@ionic/core/css/core.css";
import { defineCustomElement as defineApp } from "@ionic/core/components/ion-app.js";
import { defineCustomElement as defineButton } from "@ionic/core/components/ion-button.js";
import { defineCustomElement as defineContent } from "@ionic/core/components/ion-content.js";

defineApp();
defineButton();
defineContent();
document.getElementById("fixture").addEventListener("click", (event) => {
  event.currentTarget.textContent = "Ionic fixture ready";
});
