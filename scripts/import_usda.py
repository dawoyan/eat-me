"""Build the offline catalog from the USDA SR Legacy April 2018 CSV archive."""
import csv
import io
import json
import math
import sys
import zipfile
from pathlib import Path

terms = ("rice", "chicken", "beef", "pork", "fish", "salmon", "tuna", "egg",
         "lentils", "beans", "chickpeas", "bread", "pita", "yogurt", "milk",
         "cheese", "potato", "broccoli", "tomato", "cucumber", "carrot",
         "apple", "banana", "orange", "oats", "pasta", "oil", "butter",
         "pepper", "cabbage", "grape leaves", "bulgur", "wheat", "avocado",
         "almonds", "walnuts", "soup", "tofu", "quinoa", "spinach")
nutrients = ["1008", "1003", "1005", "1004", "1079"]

with zipfile.ZipFile(sys.argv[1]) as archive:
    def records(name):
        path, = [p for p in archive.namelist() if p.split("/")[-1] == name]
        with archive.open(path) as f:
            yield from csv.DictReader(io.TextIOWrapper(f, encoding="utf-8-sig"))

    foods = {}
    for row in records("food.csv"):
        label = row["description"]
        first = label.lower().split(",")[0]
        if len(label) <= 150 and any(word in first for word in terms):
            foods[row["fdc_id"]] = dict(name=label, id=row["fdc_id"], values=[None] * 5)
    for row in records("food_nutrient.csv"):
        food = foods.get(row["fdc_id"])
        if food and row["nutrient_id"] in nutrients and row["amount"]:
            amount = float(row["amount"])
            if not math.isfinite(amount) or amount < 0:
                raise ValueError(row)
            food["values"][nutrients.index(row["nutrient_id"])] = amount
    output = [food for food in foods.values() if any(v is not None for v in food["values"])]
    assert len(output) > 100
    target = Path(__file__).resolve().parents[1] / "app/src/main/assets/usda.json"
    target.write_text(json.dumps(output, ensure_ascii=False, separators=(",", ":")) + "\n")
    print(f"{len(output)} foods")
