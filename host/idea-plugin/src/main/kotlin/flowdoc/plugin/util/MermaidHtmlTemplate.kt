package flowdoc.plugin.util

/**
 * 生成带 svg-pan-zoom 交互的 Mermaid 图表 HTML 页面。
 *
 * 交互能力（由 svg-pan-zoom 库提供）：
 * - 初始渲染后自动 fit + center
 * - 鼠标滚轮缩放（以光标为中心）
 * - 左键拖拽平移
 * - 右下角控件：+（放大）、−（缩小）、⊡（适应窗口）
 * - 键盘：= 放大 / - 缩小 / 0 适应窗口
 * - `window._fdDragMoved`：拖拽期间为 true，节点 click 处理器应在此为 true 时直接 return
 */
object MermaidHtmlTemplate {

    /**
     * @param mermaidCode    Mermaid 源码（本函数负责转义）
     * @param onSvgReadyJs   SVG 注入完成后立即执行的 JS；
     *                       作用域内有 `diagramEl`（容器 div）和 `svgEl`（SVG 元素，可能为 null）；
     *                       此处应注册节点点击事件，**必须在 svg-pan-zoom 初始化之前执行**。
     *                       拖拽判断：`if (window._fdDragMoved) return;`
     * @param extraJs        追加到 script 末尾的额外 JS（如 `window.flowdocExportSvg = ...`）
     */
    fun build(
        mermaidCode: String,
        onSvgReadyJs: String,
        extraJs: String = ""
    ): String {
        val escaped = mermaidCode
            .replace("\\", "\\\\")
            .replace("`", "\\`")
            .replace("$", "\\$")
        return html(escaped, onSvgReadyJs, extraJs)
    }

    @Suppress("LongMethod")
    private fun html(
        escapedCode: String,
        onSvgReadyJs: String,
        extraJs: String
    ) = """<!DOCTYPE html>
<html><head><meta charset="UTF-8">
<style>
*{box-sizing:border-box;margin:0;padding:0}
html,body{width:100%;height:100%;background:#1e1f2b;overflow:hidden;
  font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;color:#d1d5db}
/* 让 SVG 充满面板 */
#diagram{width:100%;height:100%}
#diagram svg{width:100%!important;height:100%!important;display:block}
/* Mermaid 节点细节优化 */
#diagram .label,#diagram text{font-size:13px!important;font-family:inherit!important}
#diagram .node rect,#diagram .node circle,#diagram .node ellipse,
#diagram .node polygon{stroke-width:1.5px!important}
#diagram .edgePath .path{stroke-width:1.5px!important}
#diagram .cluster rect{stroke-dasharray:5 3!important}
#diagram .actor{stroke-width:1.5px!important}
#diagram .edgeLabel,#diagram .messageText{font-size:11px!important}
#diagram .edgeLabel rect{fill:#252636!important;rx:3;ry:3}
/* 控件 */
#ctrl{position:fixed;bottom:10px;right:10px;display:flex;flex-direction:column;
  gap:3px;z-index:9999}
#ctrl button{width:26px;height:26px;background:#252636;border:1px solid #3a3c55;
  border-radius:5px;color:#7a85a0;font-size:15px;line-height:1;cursor:pointer;
  display:flex;align-items:center;justify-content:center;
  transition:background 0.12s,color 0.12s}
#ctrl button:hover{background:#3a3c55;color:#d1d5db}
/* 提示 */
#hint{position:fixed;bottom:46px;right:8px;font-size:10px;color:#3a4060;
  pointer-events:none;white-space:nowrap;transition:opacity 1.5s}
/* 错误 */
#err{position:fixed;top:50%;left:50%;transform:translate(-50%,-50%);
  color:#f87171;padding:16px;text-align:center;display:none;max-width:82%;
  line-height:1.7;background:#1e1f2b;border-radius:8px;border:1px solid #3a3c55}
/* 节点右键菜单 */
#fd-ctx{position:fixed;background:#252636;border:1px solid #3a3c55;border-radius:6px;
  padding:4px 0;z-index:9999;min-width:120px;display:none;
  box-shadow:0 4px 14px rgba(0,0,0,.55);font-size:13px;user-select:none}
.fd-ctx-item{padding:6px 16px;cursor:pointer;color:#d1d5db;white-space:nowrap}
.fd-ctx-item:hover{background:#3a3c55;color:#fff}
.fd-ctx-sep{height:1px;background:#3a3c55;margin:4px 0}
/* 多实现类选择器 */
#fd-impl{position:fixed;background:#1e1a32;border:1px solid #6a1b9a;border-radius:6px;
  padding:4px 0;z-index:10000;min-width:160px;display:none;
  box-shadow:0 4px 16px rgba(106,27,154,.45);font-size:13px;user-select:none}
.fd-impl-hdr{padding:6px 16px 4px;color:#ce93d8;font-weight:600;font-size:11px;
  letter-spacing:.04em;text-transform:uppercase;border-bottom:1px solid #4a1472;margin-bottom:2px}
.fd-impl-item{padding:7px 16px;cursor:pointer;color:#e1d5f0;white-space:nowrap}
.fd-impl-item:hover{background:#4a1472;color:#fff}
</style></head>
<body>
<div id="diagram"></div>
<div id="ctrl">
  <button id="b+" title="放大 (=)">+</button>
  <button id="b-" title="缩小 (-)">&#8722;</button>
  <button id="bf" title="适应窗口 (0)">&#8865;</button>
</div>
<div id="hint">滚轮缩放&#160;&#160;·&#160;&#160;拖拽移动</div>
<div id="err"></div>
${MermaidLoader.scriptTag}
${SvgPanZoomLoader.scriptTag}
<script>
mermaid.initialize({
  startOnLoad:false, theme:'dark', securityLevel:'loose',
  themeVariables:{
    darkMode:true, background:'#1e1f2b',
    primaryColor:'#2d3044',       primaryBorderColor:'#5b7ce8',
    primaryTextColor:'#d4d8e8',   lineColor:'#4a566e',
    secondaryColor:'#252636',     tertiaryColor:'#1a1b28',
    clusterBkg:'#252636',         clusterBorder:'#3a3c55',
    edgeLabelBackground:'#252636',
    fontFamily:'-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif',
    fontSize:'13px'
  },
  flowchart:{useMaxWidth:false, htmlLabels:true, curve:'basis',
             nodeSpacing:45, rankSpacing:55},
  sequence:{useMaxWidth:false, mirrorActors:false, messageMargin:30},
  classDiagram:{useMaxWidth:false}
});

/* 拖拽标志：节点 click 处理器判断是否正在结束拖拽（基于移动距离，避免 mouseup 丢失问题） */
window._fdDragMoved = false;
var _fdDownX = 0, _fdDownY = 0;
document.addEventListener('mousedown', function(e) {
  _fdDownX = e.clientX; _fdDownY = e.clientY;
  window._fdDragMoved = false;
});
document.addEventListener('mousemove', function(e) {
  if (e.buttons === 1) {
    if (Math.abs(e.clientX - _fdDownX) > 5 || Math.abs(e.clientY - _fdDownY) > 5)
      window._fdDragMoved = true;
  }
});
document.addEventListener('mouseup', function() {
  setTimeout(function() { window._fdDragMoved = false; }, 50);
});

(async function() {
  var code = `$escapedCode`;
  window._fdCurrentMermaidCode = code;
  try {
    var res = await mermaid.render('fd-svg', code);
    var diagramEl = document.getElementById('diagram');
    diagramEl.innerHTML = res.svg || res;
    var svgEl = diagramEl.querySelector('svg');

    if (svgEl) {
      /* 去掉 Mermaid 内联 max-width，让 svg-pan-zoom 自由控制视口 */
      svgEl.style.maxWidth = 'none';

      /* ── 1. 先注册节点点击事件（必须在 svg-pan-zoom 包裹 DOM 之前） ── */
      $onSvgReadyJs

      /* ── 2. 再初始化 svg-pan-zoom ──────────────────────────────────── */
      if (typeof svgPanZoom !== 'undefined') {
        var pz = svgPanZoom(svgEl, {
          zoomEnabled:             true,
          panEnabled:              true,
          controlIconsEnabled:     false,
          fit:                     true,
          center:                  true,
          minZoom:                 0.05,
          maxZoom:                 20,
          zoomScaleSensitivity:    0.25,
          dblClickZoomEnabled:     false,
          mouseWheelZoomEnabled:   true,
          preventMouseEventsDefault: false,
        });
        window._panZoom = pz;
      }
    }
  } catch(e) {
    var err = document.getElementById('err');
    err.innerHTML = '<b>渲染失败</b><br><code style="font-size:11px">' + e.message + '</code>';
    err.style.display = 'block';
  }
}());

/* ── 控件按钮 ─────────────────────────────────────────────────── */
document.getElementById('b+').onclick = function() {
  if (window._panZoom) window._panZoom.zoomIn();
};
document.getElementById('b-').onclick = function() {
  if (window._panZoom) window._panZoom.zoomOut();
};
document.getElementById('bf').onclick = function() {
  if (window._panZoom) { window._panZoom.fit(); window._panZoom.center(); }
};

/* ── 键盘快捷键 ───────────────────────────────────────────────── */
document.addEventListener('keydown', function(e) {
  if (e.target.tagName === 'INPUT' || e.target.tagName === 'TEXTAREA') return;
  if (!window._panZoom) return;
  if (e.key === '=' || e.key === '+') window._panZoom.zoomIn();
  else if (e.key === '-') window._panZoom.zoomOut();
  else if (e.key === '0') { window._panZoom.fit(); window._panZoom.center(); }
});

/* ── 3s 后淡出提示 ───────────────────────────────────────────── */
setTimeout(function() {
  var h = document.getElementById('hint');
  if (h) h.style.opacity = '0';
}, 3000);

$extraJs
</script>
</body></html>"""
}
