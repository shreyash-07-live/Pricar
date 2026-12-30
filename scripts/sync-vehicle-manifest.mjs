import fs from "fs";
import path from "path";

const ROOT = path.resolve(process.cwd(), "app/src/main/assets/vehicles");
const MANIFEST_PATH = path.join(ROOT, "manifest.json");
const CATALOG_JS_PATH = path.join(ROOT, "catalog.js");
const IMG_EXTS = [".webp", ".jpg", ".jpeg", ".png"];

function findImage(dir, baseName) {
  for (const ext of IMG_EXTS) {
    const p = path.join(dir, baseName + ext);
    if (fs.existsSync(p)) return baseName + ext;
  }
  return null;
}

function scanExterior360(dir) {
  const extDir = path.join(dir, "exterior");
  if (!fs.existsSync(extDir)) return { frames: 0, files: [] };
  const files = fs
    .readdirSync(extDir)
    .filter((f) => IMG_EXTS.includes(path.extname(f).toLowerCase()))
    .filter((f) => /^frame_\d+/i.test(f))
    .sort((a, b) => {
      const na = parseInt(a.match(/\d+/)[0], 10);
      const nb = parseInt(b.match(/\d+/)[0], 10);
      return na - nb;
    });
  return {
    frames: files.length,
    files: files.map((f) => "exterior/" + f),
  };
}

if (!fs.existsSync(MANIFEST_PATH)) {
  console.error("manifest.json not found at", MANIFEST_PATH);
  process.exit(1);
}

const manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, "utf8"));
let withHero = 0;
let with360 = 0;

for (const v of manifest.vehicles) {
  const dir = path.join(ROOT, v.brandSlug, v.modelSlug);
  const exists = fs.existsSync(dir);
  const hero = exists ? findImage(dir, "hero") : null;
  const thumbnail = exists ? findImage(dir, "thumb") : null;
  const interior = exists ? findImage(dir, "interior") : null;
  const open = exists ? findImage(dir, "open") : null;
  const seq = exists ? scanExterior360(dir) : { frames: 0, files: [] };

  v.assets = {
    hero: hero ? `${v.assetDir}/${hero}` : null,
    thumbnail: thumbnail ? `${v.assetDir}/${thumbnail}` : null,
    interior: interior ? `${v.assetDir}/${interior}` : null,
    open: open ? `${v.assetDir}/${open}` : null,
    exterior360: {
      frames: seq.frames,
      files: seq.files.map((f) => `${v.assetDir}/${f}`),
    },
  };

  if (v.assets.hero) withHero++;
  if (v.assets.exterior360.frames >= 12) with360++;
}

manifest.updatedAt = new Date().toISOString();
fs.writeFileSync(MANIFEST_PATH, JSON.stringify(manifest, null, 2) + "\n", "utf8");
fs.writeFileSync(
  CATALOG_JS_PATH,
  `/* Auto-generated offline vehicle catalog for PriCar WebView (zero remote URLs) */\nwindow.PRICAR_VEHICLE_CATALOG = ${JSON.stringify(manifest)};\n`,
  "utf8"
);

console.log(
  `Synced ${manifest.vehicles.length} vehicles (${withHero} with hero photo, ${with360} with sequential 360 frames).`
);
