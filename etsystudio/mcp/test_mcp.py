"""End-to-end test of the Thumbnail Generator MCP server over stdio, the way an MCP client (Claude Desktop) uses it.

Run:  python test_mcp.py [folder-with-test-photos] [--no-cutout] [--verbose]
Photos: etsystudio/test_images (Round_copy.jpg, Photo_B_Plate.png, rounded10in.png, ref_short_title.png).
Writes into a temporary folder and deletes it afterwards.
"""
import asyncio, base64, json, os, shutil, sys, tempfile
from pathlib import Path

from mcp import ClientSession
from mcp.client.stdio import StdioServerParameters, stdio_client

HERE = Path(__file__).resolve().parent
ARGS = [a for a in sys.argv[1:] if not a.startswith("--")]
PHOTOS = Path(ARGS[0]) if ARGS else HERE.parent / "test_images"
SKIP_CUTOUT = "--no-cutout" in sys.argv
results = []
SERVER_LOG = sys.stderr if "--verbose" in sys.argv else open(os.devnull, "w")   # the server logs the errors these tests cause on purpose


def check(name, ok, detail=""):
    results.append((name, ok))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def texts(r):
    return "\n".join(c.text for c in r.content if getattr(c, "type", "") == "text")


def images(r):
    return [c for c in r.content if getattr(c, "type", "") == "image"]


def img_size(path):
    """(width, height) of a PNG or JPEG, without needing an image library."""
    b = Path(path).read_bytes()
    if b[:4] == b"\x89PNG":
        return int.from_bytes(b[16:20], "big"), int.from_bytes(b[20:24], "big")
    i = 2
    while b[i] == 0xFF and b[i + 1] not in (0xC0, 0xC1, 0xC2):
        i += 2 + int.from_bytes(b[i + 2:i + 4], "big")
    return int.from_bytes(b[i + 7:i + 9], "big"), int.from_bytes(b[i + 5:i + 7], "big")


async def main():
    tmp = Path(tempfile.mkdtemp(prefix="etsystudio_mcp_test_"))
    # a saved-presets file like the one the app exports
    presets = tmp / "etsystudio-presets.json"
    presets.write_text(json.dumps({"app": "EtsyStudio", "kind": "presets", "version": 1, "presets": [
        {"name": "Red Sale", "data": {"style": "bar", "colorAcc": "#ef4444", "font": "Bebas Neue"}}]}))
    env = dict(os.environ, ETSYSTUDIO_PRESETS=str(presets), ETSYSTUDIO_PROFILE=str(tmp / "profile"))
    params = StdioServerParameters(command=sys.executable, args=[str(HERE / "etsystudio_mcp.py")], env=env)
    out = tmp / "out"
    try:
        async with stdio_client(params, errlog=SERVER_LOG) as (r, w), ClientSession(r, w) as s:
            await s.initialize()
            tools = {t.name: t for t in (await s.list_tools()).tools}
            check("tools listed", {"make_thumbnail", "make_banner", "make_custom_size", "make_thumbnails",
                                   "list_presets", "list_photos", "describe_settings"} <= set(tools), ", ".join(sorted(tools)))
            check("tool descriptions carry the parameter notes", "remove_background" in (tools["make_thumbnail"].description or ""))

            r1 = await s.call_tool("list_presets", {})
            t = texts(r1)
            if r1.is_error:   # nothing else can work: show why in one line
                print("FAIL the renderer did not start:", t)
                return False
            check("presets: built-ins and saved file", "Default Look" in t and "Red Sale" in t, t.splitlines()[1] if t else "")

            r2 = await s.call_tool("list_photos", {"folder": str(PHOTOS)})
            check("list_photos finds the test photos", "Round_copy.jpg" in texts(r2))

            r3 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "rounded10in.png"),
                                   "title": "Desk Organizer Kit", "subtitle": "Sample Fit (V1)", "output_folder": str(out)})
            f = out / "rounded10in_thumbnail.jpg"
            check("make_thumbnail saves a 2000x2000 JPG under 1 MB", f.exists() and img_size(f) == (2000, 2000) and f.stat().st_size <= 1e6, texts(r3).splitlines()[0])
            check("reply has a preview image", len(images(r3)) == 1 and images(r3)[0].mime_type == "image/jpeg")
            check("short title not shrunk, crops clear", "auto-fit" not in texts(r3) and "all clear" in texts(r3))

            r4 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Round_copy.jpg"),
                                   "title": '6.5" Wall Shelf Bracket Kit', "subtitle": "Sample Fit", "output_folder": str(out),
                                   "file_name": "shelfkit", "preview": False})
            t = texts(r4)
            check("long title auto-fits (~124)", "auto-fit → 12" in t and "all clear" in t, t.splitlines()[0])
            check("preview can be turned off", not images(r4))

            r5 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "Red", "preset": "Red Sale",
                                   "ratio": "5:4", "output_folder": str(out), "file_name": "red", "format": "png", "preview": False})
            check("saved preset + 5:4 + PNG", img_size(out / "red_thumbnail.png") == (2000, 1600) and "style bar" in texts(r5), texts(r5).splitlines()[0])

            r6 = await s.call_tool("make_banner", {"photo": str(PHOTOS / "Photo_B_Plate.png"), "title": "Example Shop",
                                   "subtitle": "Handmade and 3D printed", "size": "big", "output_folder": str(out), "preview": False})
            check("make_banner big = 2400x600", img_size(out / "Photo_B_Plate_big_banner.jpg") == (2400, 600), texts(r6).splitlines()[0])

            r7 = await s.call_tool("make_custom_size", {"photo": str(PHOTOS / "Photo_B_Plate.png"), "width": 1080, "height": 1350,
                                   "title": "Front Shelf Mount", "subtitle": "Wide Shelf", "output_folder": str(out),
                                   "callouts": [{"text": "No drilling", "x": .5, "y": .6, "label_x": .3, "label_y": .85}],
                                   "settings": {"colorAcc": "#22c55e"}, "shift_y": 5})
            check("custom size with callout + overrides", img_size(out / "Photo_B_Plate_1080x1350.jpg") == (1080, 1350), texts(r7).splitlines()[0])

            r8 = await s.call_tool("make_thumbnails", {"output_folder": str(out), "previews": True, "jobs": [
                {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "Drawer Insert", "subtitle": "Small / Extra Large", "file_name": "batch_a"},
                {"photo": str(PHOTOS / "missing.jpg"), "title": "Nope"},
                {"photo": str(PHOTOS / "Photo_B_Plate.png"), "title": "Plate Mount", "subtitle": "Wide", "file_name": "batch_b"}]})
            t = texts(r8)
            check("batch: 2 made, bad path reported, rest continue", t.startswith("2 of 3") and "✗" in t and len(images(r8)) == 2, t.splitlines()[0])

            # Two photos that would land on one name (case differs - Windows doesn't care): both kept, the second renamed.
            r8b = await s.call_tool("make_thumbnails", {"output_folder": str(out), "previews": False, "jobs": [
                {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "One", "file_name": "dup"},
                {"photo": str(PHOTOS / "Photo_B_Plate.png"), "title": "Two", "file_name": "DUP"}]})
            t = texts(r8b)
            check("batch: same name twice keeps both", t.startswith("2 of 2") and (out / "dup_thumbnail.jpg").exists()
                  and (out / "DUP_2_thumbnail.jpg").exists(), t.splitlines()[0])

            r9 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "x", "preset": "Nope"})
            check("unknown preset is a clear error", r9.is_error and "Unknown preset" in texts(r9), texts(r9)[:80])
            r10 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "x", "settings": {"bogus": 1}})
            check("unknown setting is a clear error", r10.is_error and "Unknown setting" in texts(r10), texts(r10)[:80])

            r13 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "x", "settings": {"style": "Top Bar"}})
            check("invalid style is refused with the choices", r13.is_error and "topbar" in texts(r13), texts(r13)[:100])
            r14 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "x", "settings": {"sizeTop": "big"}})
            check("invalid number is refused clearly", r14.is_error and "a number" in texts(r14), texts(r14)[:100])

            fit = tmp / "fit"
            r15 = await s.call_tool("make_thumbnails", {"output_folder": str(fit), "previews": False, "jobs": [
                {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "Shelf Kit", "versions": ["Sample Fit (V1)", "Sample Fit (V2)", "Sample Fit (XL)"]}]})
            names = sorted(f.name for f in fit.iterdir())
            check("versions: one file each, named by version", texts(r15).startswith("3 of 3") and names == [
                f"Round_copy_sample-fit-{x}_thumbnail.jpg" for x in ("v1", "v2", "xl")], str(names))
            same = tmp / "same"
            await s.call_tool("make_thumbnails", {"output_folder": str(same), "previews": False, "jobs": [
                {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "Kit", "subtitle": x} for x in ("V1", "V2", "V2")]})
            check("same photo several times never overwrites", len(list(same.iterdir())) == 3, str(sorted(f.name for f in same.iterdir())))
            r16 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "Kit", "output_folder": str(same), "preview": False})
            check("replacing an earlier file is reported", "Replaced" in texts(r16))
            async with stdio_client(params, errlog=SERVER_LOG) as (a, b), ClientSession(a, b) as s2:
                await s2.initialize()
                r17 = await s2.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Round_copy.jpg"), "title": "Two", "output_folder": str(out), "file_name": "second", "preview": False})
                check("a second Claude window works at the same time", not r17.is_error and (out / "second_thumbnail.jpg").exists(), texts(r17)[:80])

            r11 = await s.call_tool("describe_settings", {})
            check("describe_settings lists defaults", '"sizeTop": 150' in texts(r11))

            if not SKIP_CUTOUT:
                r12 = await s.call_tool("make_thumbnail", {"photo": str(PHOTOS / "Photo_B_Plate.png"), "title": "Plate Mount",
                                        "remove_background": True, "zoom": 0.8, "output_folder": str(out), "file_name": "cutout",
                                        "preview": False}, read_timeout_seconds=600)
                ok = not r12.is_error and (out / "cutout_thumbnail.jpg").exists()
                check("background removal through the MCP", ok and "Background removed" in texts(r12), texts(r12)[:120])
                if ok:
                    shutil.copy(out / "cutout_thumbnail.jpg", HERE / "_last_cutout_preview.png") if os.environ.get("KEEP_PREVIEW") else None
            if os.environ.get("KEEP_PREVIEW"):
                for name in ["rounded10in_thumbnail.jpg", "shelfkit_thumbnail.jpg", "Photo_B_Plate_1080x1350.jpg"]:
                    shutil.copy(out / name, HERE / f"_last_{name}")
        # presets saved in the farm's Thumbnails tab are what Claude uses, with no presets file set
        farm = tmp / "farmdata" / "etsystudio" / "kv"
        farm.mkdir(parents=True)
        (farm / "etsy_studio_presets_v1.txt").write_text(json.dumps([{"name": "From The Farm", "data": {"style": "badge"}}]))
        env2 = {k: v for k, v in env.items() if k != "ETSYSTUDIO_PRESETS"}
        env2["ETSYSTUDIO_FARM_DATA"] = str(tmp / "farmdata")
        params2 = StdioServerParameters(command=sys.executable, args=[str(HERE / "etsystudio_mcp.py")], env=env2)
        async with stdio_client(params2, errlog=SERVER_LOG) as (r, w), ClientSession(r, w) as s:
            await s.initialize()
            t = texts(await s.call_tool("list_presets", {}))
            check("presets saved in the farm tab are offered", "From The Farm" in t, t.splitlines()[-1] if t else "")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    fails = [n for n, ok in results if not ok]
    print(f"\n{len(results) - len(fails)}/{len(results)} passed")
    sys.exit(1 if fails else 0)


if asyncio.run(main()) is False:
    sys.exit(1)
