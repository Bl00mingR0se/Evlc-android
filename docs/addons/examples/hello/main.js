// A screen is a description (JSON), never a view. evlc.ui.render sends the whole screen each time.
let taps = 0;

function show() {
  const name = evlc.storage.get("name") || "";
  evlc.ui.render({
    type: "column",
    children: [
      { type: "text", style: "title", text: name ? "Hello, " + name : "Hello" },
      { type: "text", style: "caption", text: evlc.addon.id + " " + evlc.addon.version + ", interface " + evlc.apiLevel },
      { type: "spacer" },
      { type: "input", id: "name", hint: "Your name", value: name },
      { type: "button", id: "save", text: "Remember my name" },
      { type: "divider" },
      { type: "text", text: "Taps: " + taps },
      { type: "button", id: "tap", text: "Tap me" }
    ]
  });
}

function onStart() {
  show();
}

function onAction(id, payload) {
  if (id === "save") {
    evlc.storage.set("name", payload.inputs.name || "");
    evlc.ui.toast("Saved");
  } else if (id === "tap") {
    taps += 1;
  }
  show();
}
