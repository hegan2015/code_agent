'use strict';

/* 零依赖、escape-first 的 Markdown 渲染器。
 * 安全约束：所有原始文本先 HTML 转义，再做结构/inline 变换；
 * 链接仅允许 http/https/mailto，杜绝 javascript: 与 data: 注入。
 * 输出 HTML 字符串；代码块复制按钮由调用方在插入 DOM 后绑定（MD.bindCopy）。
 */
const MD = (function () {
  function esc(s) {
    return String(s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function safeUrl(u) {
    var t = String(u).trim();
    if (/^(https?:|mailto:)/i.test(t)) return t;
    return null;
  }

  function inline(text) {
    var codes = [];
    var s = text.replace(/`([^`]+)`/g, function (m, c) {
      codes.push('<code class="ic">' + c + '</code>');
      return '@@IC' + (codes.length - 1) + '@@';
    });
    s = s.replace(/!\[([^\]]*)\]\(([^)\s]+)\)/g, function (m, alt, url) {
      var u = safeUrl(url);
      return u ? '<img class="mdimg" alt="' + alt + '" src="' + u + '">' : m;
    });
    s = s.replace(/\[([^\]]+)\]\(([^)\s]+)\)/g, function (m, label, url) {
      var u = safeUrl(url);
      return u ? '<a href="' + u + '" target="_blank" rel="noopener noreferrer">' + label + '</a>' : m;
    });
    s = s.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
    s = s.replace(/__([^_]+)__/g, '<strong>$1</strong>');
    s = s.replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>');
    s = s.replace(/~~([^~]+)~~/g, '<del>$1</del>');
    s = s.replace(/@@IC(\d+)@@/g, function (m, i) { return codes[Number(i)]; });
    return s;
  }

  function codeBlock(lang, code) {
    var label = lang ? esc(lang) : 'text';
    return '<div class="codeblock">'
      + '<div class="codehead"><span class="codelang">' + label + '</span>'
      + '<button class="codecopy" type="button">复制</button></div>'
      + '<pre><code>' + esc(code) + '</code></pre></div>';
  }

  function render(src) {
    if (src == null) return '';
    var text = String(src).replace(/\r\n/g, '\n');
    var blocks = [];
    // 抠出围栏代码块（含未闭合的流式尾块）
    text = text.replace(/(^|\n)([ \t]*)(```|~~~)([^\n]*)\n([\s\S]*?)(?:\n[ \t]*\3[ \t]*(?=\n|$)|$)/g,
      function (m, pre, indent, fence, lang, body) {
        blocks.push(codeBlock(lang.trim(), body));
        return pre + '@@CB' + (blocks.length - 1) + '@@';
      });

    // escape-first：此后所有结构/inline 变换都在已转义文本上进行
    text = esc(text);

    var lines = text.split('\n');
    var out = [];
    var i = 0;
    var para = [];
    var listType = null;
    var listItems = [];

    function flushPara() {
      if (para.length) {
        out.push('<p>' + inline(para.join(' ')) + '</p>');
        para = [];
      }
    }
    function flushList() {
      if (listType) {
        out.push('<' + listType + '>' + listItems.map(function (it) {
          return '<li>' + inline(it) + '</li>';
        }).join('') + '</' + listType + '>');
        listType = null;
        listItems = [];
      }
    }

    while (i < lines.length) {
      var line = lines[i];
      var cb = line.match(/^@@CB(\d+)@@$/);
      if (cb) {
        flushPara(); flushList();
        out.push(blocks[Number(cb[1])]);
        i++; continue;
      }
      if (/^\s*$/.test(line)) {
        flushPara(); flushList();
        i++; continue;
      }
      var h = line.match(/^(#{1,6})\s+(.*)$/);
      if (h) {
        flushPara(); flushList();
        var lvl = h[1].length;
        out.push('<h' + lvl + ' class="mdh">' + inline(h[2]) + '</h' + lvl + '>');
        i++; continue;
      }
      if (/^\s*([-*_])\s*(\1\s*){2,}$/.test(line)) {
        flushPara(); flushList();
        out.push('<hr>');
        i++; continue;
      }
      if (/^\s*&gt;\s?/.test(line)) {
        flushPara(); flushList();
        var quote = [];
        while (i < lines.length && /^\s*&gt;\s?/.test(lines[i])) {
          quote.push(lines[i].replace(/^\s*&gt;\s?/, ''));
          i++;
        }
        out.push('<blockquote>' + inline(quote.join(' ')) + '</blockquote>');
        continue;
      }
      // 表格：当前行含 | 且下一行是分隔行
      if (line.indexOf('|') >= 0 && i + 1 < lines.length &&
          /^\s*\|?[\s:|-]+\|?\s*$/.test(lines[i + 1]) && lines[i + 1].indexOf('-') >= 0) {
        flushPara(); flushList();
        var headCells = splitRow(line);
        i += 2;
        var rows = [];
        while (i < lines.length && lines[i].indexOf('|') >= 0 && !/^\s*$/.test(lines[i])) {
          rows.push(splitRow(lines[i]));
          i++;
        }
        var thead = '<tr>' + headCells.map(function (c) { return '<th>' + inline(c) + '</th>'; }).join('') + '</tr>';
        var tbody = rows.map(function (r) {
          return '<tr>' + r.map(function (c) { return '<td>' + inline(c) + '</td>'; }).join('') + '</tr>';
        }).join('');
        out.push('<div class="tablewrap"><table><thead>' + thead + '</thead><tbody>' + tbody + '</tbody></table></div>');
        continue;
      }
      var ul = line.match(/^\s*[-*+]\s+(.*)$/);
      var ol = line.match(/^\s*\d+[.)]\s+(.*)$/);
      if (ul || ol) {
        flushPara();
        var want = ul ? 'ul' : 'ol';
        if (listType && listType !== want) flushList();
        listType = want;
        listItems.push((ul || ol)[1]);
        i++; continue;
      }
      flushList();
      para.push(line.trim());
      i++;
    }
    flushPara(); flushList();
    return out.join('\n');
  }

  function splitRow(line) {
    var t = line.trim().replace(/^\|/, '').replace(/\|$/, '');
    return t.split('|').map(function (c) { return c.trim(); });
  }

  function bindCopy(root) {
    root.querySelectorAll('.codecopy').forEach(function (btn) {
      if (btn.dataset.bound) return;
      btn.dataset.bound = '1';
      btn.addEventListener('click', function () {
        var pre = btn.closest('.codeblock').querySelector('pre');
        var txt = pre ? pre.innerText : '';
        copyText(txt).then(function () {
          btn.textContent = '已复制';
          setTimeout(function () { btn.textContent = '复制'; }, 1200);
        });
      });
    });
  }

  function copyText(txt) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      return navigator.clipboard.writeText(txt).catch(function () { fallbackCopy(txt); });
    }
    fallbackCopy(txt);
    return Promise.resolve();
  }
  function fallbackCopy(txt) {
    var ta = document.createElement('textarea');
    ta.value = txt;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    try { document.execCommand('copy'); } catch (e) {}
    document.body.removeChild(ta);
  }

  // 简易 diff：Edit 工具 old_string/new_string → 红绿行
  function diff(oldStr, newStr) {
    var a = String(oldStr == null ? '' : oldStr).split('\n');
    var b = String(newStr == null ? '' : newStr).split('\n');
    var html = ['<div class="diff">'];
    a.forEach(function (l) { html.push('<div class="dl del">- ' + esc(l) + '</div>'); });
    b.forEach(function (l) { html.push('<div class="dl add">+ ' + esc(l) + '</div>'); });
    html.push('</div>');
    return html.join('');
  }

  return { render: render, bindCopy: bindCopy, copyText: copyText, diff: diff, esc: esc };
})();