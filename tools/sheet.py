"""Joins screenshots side by side: sheet.py out.jpg a.png b.png ..."""
import sys
from PIL import Image
im = [Image.open(x).convert("RGB") for x in sys.argv[2:]]
im = [i.resize((540, i.height * 540 // i.width)) for i in im]
o = Image.new("RGB", (540 * len(im), max(i.height for i in im)))
for k, i in enumerate(im): o.paste(i, (k * 540, 0))
o.save(sys.argv[1])
