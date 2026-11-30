/** Render the pinned page and report the content height to the Android Web component. */
export function codexMathRenderScript(html: string, revision: number, dark: boolean): string {
  const payload = JSON.stringify(html).replace(/\u2028/g, '\\u2028').replace(/\u2029/g, '\\u2029');
  return `(() => {
    const content = document.getElementById('message');
    if (!content || !window.katex || typeof window.renderCodexMath !== 'function' || !window.codexMathLinks) return;
    window.renderCodexMath(${payload}, ${revision}, ${dark});
    if (window.codexMathMeasure) window.removeEventListener('resize', window.codexMathMeasure);
    if (window.codexMathObserver) window.codexMathObserver.disconnect();
    const report = () => {
      const height = Math.ceil(Math.max(content.getBoundingClientRect().height, content.scrollHeight));
      window.codexMathLinks.resize(height, ${revision});
    };
    window.codexMathMeasure = report;
    window.addEventListener('resize', report);
    if (typeof ResizeObserver === 'function') {
      window.codexMathObserver = new ResizeObserver(report);
      window.codexMathObserver.observe(content);
    }
    if (document.fonts) document.fonts.ready.then(report);
    report();
  })()`;
}
