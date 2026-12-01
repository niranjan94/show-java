const { Application, Label, Page } = require("@nativescript/core");

Application.run({
  create() {
    const label = new Label();
    label.text = "NativeScript fixture";
    const page = new Page();
    page.content = label;
    return page;
  },
});
