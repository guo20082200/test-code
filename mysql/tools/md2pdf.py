#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
md2pdf — 把 Markdown 转成 PDF，支持 mermaid 流程图渲染。

依赖:
  - pandoc        (md -> html)
  - google-chrome (mermaid 渲染 + 打印 PDF)
  - Python3 + Pillow (裁剪 mermaid 图白边)

用法:
  python3 md2pdf.py 输入.md [输出.pdf]

  不指定输出时, 默认在输入同目录生成 同名.pdf
  依赖文件 mermaid.min.js / md.css 需与本脚本放在同一目录。
"""

import argparse
import base64
import os
import re
import shutil
import subprocess
import sys
import tempfile

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
MERMAID_JS = os.path.join(TOOLS_DIR, 'mermaid.min.js')
CSS = os.path.join(TOOLS_DIR, 'md.css')


def have(cmd):
    return shutil.which(cmd) is not None


def check_deps():
    missing = []
    for c in ('pandoc', 'google-chrome'):
        if not have(c):
            missing.append(c)
    if not os.path.exists(MERMAID_JS):
        missing.append('mermaid.min.js (tools 目录)')
    if not os.path.exists(CSS):
        missing.append('md.css (tools 目录)')
    if missing:
        sys.exit('缺少依赖: ' + ', '.join(missing))


def chrome_screenshot(url, out_png, prof):
    subprocess.run([
        'google-chrome', '--headless', '--no-sandbox', '--disable-gpu',
        '--disable-dev-shm-usage', '--hide-scrollbars',
        '--allow-file-access-from-files', f'--user-data-dir={prof}',
        '--virtual-time-budget=12000', '--window-size=900,1800',
        f'--screenshot={out_png}', url
    ], check=True, capture_output=True)


def render_mermaid(blocks, workdir):
    """把每个 mermaid 块渲染成裁剪后的 PNG, 返回图片路径列表。"""
    from PIL import Image, ImageChops
    imgs = []
    for idx, code in enumerate(blocks):
        html = ('<!DOCTYPE html><html><head><meta charset="utf-8">'
                '<style>body{margin:0;padding:10px;background:#fff;}.mermaid{text-align:center;}</style>'
                f'<script src="{MERMAID_JS}"></script></head><body>'
                f'<div class="mermaid">{code}</div>'
                '<script>mermaid.initialize({startOnLoad:true,theme:"default",securityLevel:"loose",'
                'flowchart:{useMaxWidth:false,htmlLabels:true}});</script></body></html>')
        hpath = os.path.join(workdir, f'fig{idx}.html')
        png = os.path.join(workdir, f'fig{idx}.png')
        with open(hpath, 'w', encoding='utf-8') as f:
            f.write(html)
        chrome_screenshot(f'file://{hpath}', png, os.path.join(workdir, f'prof{idx}'))

        im = Image.open(png).convert('RGB')
        bg = Image.new('RGB', im.size, (255, 255, 255))
        bbox = ImageChops.difference(im, bg).getbbox()
        if bbox:
            pad = 20
            w, h = im.size
            im = im.crop((max(bbox[0] - pad, 0), max(bbox[1] - pad, 0),
                          min(bbox[2] + pad, w), min(bbox[3] + pad, h)))
            im.save(png)
        imgs.append(png)
        print(f'  mermaid 图 {idx + 1}/{len(blocks)} 渲染完成 (尺寸 {Image.open(png).size})')
    return imgs


def main():
    ap = argparse.ArgumentParser(description='Markdown 转 PDF (支持 mermaid)')
    ap.add_argument('input', help='输入的 .md 文件')
    ap.add_argument('output', nargs='?', help='输出的 .pdf 文件(默认同目录同名)')
    args = ap.parse_args()

    md_path = os.path.abspath(args.input)
    if not os.path.exists(md_path):
        sys.exit(f'文件不存在: {md_path}')
    out_pdf = os.path.abspath(args.output) if args.output else os.path.splitext(md_path)[0] + '.pdf'

    check_deps()

    with tempfile.TemporaryDirectory(prefix='md2pdf_') as workdir:
        md_text = open(md_path, encoding='utf-8').read()
        blocks = re.findall(r'```mermaid\s*\n(.*?)\n```', md_text, re.S)
        print(f'mermaid 块: {len(blocks)} 个')

        imgs = render_mermaid(blocks, workdir) if blocks else []

        doc_html = os.path.join(workdir, 'doc.html')
        subprocess.run(['pandoc', md_path, '-f', 'gfm', '-t', 'html5',
                        '--standalone', '-c', CSS, '-o', doc_html], check=True)
        html_text = open(doc_html, encoding='utf-8').read()

        if imgs:
            counter = [0]

            def replace(_match):
                idx = counter[0]
                counter[0] += 1
                b64 = base64.b64encode(open(imgs[idx], 'rb').read()).decode()
                return ('<div style="text-align:center;margin:12px 0;">'
                        f'<img style="max-width:75%;height:auto;" '
                        f'src="data:image/png;base64,{b64}"/></div>')

            html_text, n = re.subn(
                r'<pre class="mermaid"><code>.*?</code></pre>',
                replace, html_text, flags=re.S)
            print(f'内联替换 mermaid 块: {n} 个')
            open(doc_html, 'w', encoding='utf-8').write(html_text)

        subprocess.run([
            'google-chrome', '--headless', '--no-sandbox', '--disable-gpu',
            '--disable-dev-shm-usage', '--hide-scrollbars',
            f'--user-data-dir={os.path.join(workdir, "prof_final")}',
            '--virtual-time-budget=15000', '--run-all-compositor-stages-before-draw',
            f'--print-to-pdf={out_pdf}', '--no-pdf-header-footer', f'file://{doc_html}'
        ], check=True)

    print(f'已生成: {out_pdf}')


if __name__ == '__main__':
    main()
