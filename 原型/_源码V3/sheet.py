# 把几张截图拼成一张拼图（每张缩到一半），省得逐张看。用法：python sheet.py <输出> <图1> <图2> ...
import sys
from PIL import Image
out, files = sys.argv[1], sys.argv[2:]
ims = [Image.open(f) for f in files]
cols = 2 if len(ims) > 2 else len(ims)
rows = (len(ims) + cols - 1) // cols
cellw = max(i.width for i in ims) // 2
cellh = max(i.height for i in ims) // 2
sheet = Image.new('RGB', (cols * cellw + (cols + 1) * 8, rows * cellh + (rows + 1) * 8), (120, 128, 140))
for k, im in enumerate(ims):
    t = im.resize((im.width // 2, im.height // 2), Image.LANCZOS)
    sheet.paste(t, (8 + (k % cols) * (cellw + 8), 8 + (k // cols) * (cellh + 8)))
sheet.save(out)
print(out, sheet.size)
