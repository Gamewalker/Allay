"""Minecraft 1.21.1 (the NeoForge mod's version) writes some of its data differently from the jar the other tests use. A tiny jar in its format."""
import json
import zipfile

from graph import build


def test_the_1_21_1_formats_are_read(tmp_path):
    recipe = {"type": "minecraft:crafting_shaped", "pattern": ["XX", "#Y"], "result": {"id": "minecraft:thing", "count": 1},
              "key": {"X": {"item": "minecraft:stick"}, "#": {"tag": "minecraft:planks"}, "Y": [{"item": "minecraft:coal"}, {"item": "minecraft:charcoal"}]}}
    wool = {"pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": "minecraft:white_wool"}]}]}
    files = {
        "recipe/thing": recipe,
        "tags/item/planks": {"values": ["minecraft:oak_planks", "minecraft:birch_planks"]},
        "loot_table/blocks/iron_ore": {"pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": "minecraft:raw_iron"}]}]},
        "loot_table/blocks/diamond_ore": {"pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": "minecraft:diamond"}]}]},
        "tags/block/mineable/pickaxe": {"values": ["minecraft:iron_ore", "minecraft:diamond_ore"]},
        "tags/block/incorrect_for_wooden_tool": {"values": ["minecraft:iron_ore", "minecraft:diamond_ore"]},
        "tags/block/incorrect_for_stone_tool": {"values": ["minecraft:diamond_ore"]},                  # there are no copper tools
        **{f"tags/block/incorrect_for_{t}_tool": {"values": []} for t in ("iron", "diamond", "netherite")},
        "loot_table/entities/sheep": {"pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": "minecraft:mutton"}]}]},
        "loot_table/entities/sheep/white": wool,
    }
    jar = tmp_path / "1.21.1.jar"
    with zipfile.ZipFile(jar, "w") as z:
        for name, data in files.items():
            z.writestr(f"data/minecraft/{name}.json", json.dumps(data))
    recipes, gathering, _ = build.parse(jar)

    assert {(r["target"].split(":")[0], r["count"]) for r in recipes["requires"]} == {("minecraft", 2), ("#minecraft", 1), ("inline", 1)}
    assert {a["id"]: a["minTier"] for a in gathering["actions"] if a["verb"] == "Mine"} == {"mine:minecraft:iron_ore": "stone",
                                                                                            "mine:minecraft:diamond_ore": "iron"}
    drops = {(c["action"], c["item"]): c["count"] for c in gathering["creates"]}
    assert drops["kill:minecraft:sheep", "minecraft:white_wool"] == 1 and drops["kill:minecraft:sheep", "minecraft:mutton"] == 1
    assert drops["shear:minecraft:sheep", "minecraft:white_wool"] == 2
