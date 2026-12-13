// Needs the network permission for api.github.com (see manifest.json).
const RELEASE_URL = "https://api.github.com/repos/Bl00mingR0se/Evlc-android/releases/tags/evlc-release-latest";

async function load() {
  evlc.ui.render({ type: "column", children: [
    { type: "text", style: "title", text: "Latest release" },
    { type: "progress" }
  ] });
  const response = await evlc.http.get(RELEASE_URL, { headers: { Accept: "application/vnd.github+json" } });
  if (!response.ok) {
    evlc.ui.render({ type: "column", children: [
      { type: "text", style: "title", text: "Latest release" },
      { type: "text", text: "GitHub answered " + response.status + "." },
      { type: "button", id: "again", text: "Try again" }
    ] });
    return;
  }
  const release = JSON.parse(response.body);
  const files = (release.assets || []).map(function (asset) {
    return { id: "asset-" + asset.id, title: asset.name, subtitle: Math.round(asset.size / 1048576) + " MB" };
  });
  evlc.ui.render({ type: "column", children: [
    { type: "text", style: "title", text: release.name || release.tag_name },
    { type: "text", style: "caption", text: "Published " + release.published_at },
    { type: "spacer" },
    { type: "list", items: files },
    { type: "spacer" },
    { type: "button", id: "again", text: "Check again" }
  ] });
}

async function onStart() {
  await load();
}

async function onAction(id) {
  if (id === "again") await load();
}
