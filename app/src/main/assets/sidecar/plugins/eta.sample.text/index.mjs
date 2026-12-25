// Eta 侧车插件图随附的最小示例：演示声明服务、注册方法与调用依赖。
export default function setup(ctx) {
  const service = Object.freeze({
    uppercase(value) {
      return String(value ?? '').toUpperCase();
    },
    reverse(value) {
      return Array.from(String(value ?? '')).reverse().join('');
    },
    stats(value) {
      const text = String(value ?? '');
      const trimmed = text.trim();
      return {
        chars: Array.from(text).length,
        words: trimmed ? trimmed.split(/\s+/).length : 0,
      };
    },
  });
  ctx.provide('eta.sample.text', service);
  ctx.registerMethod('format', (params) => {
    const text = typeof params.text === 'string' ? params.text : '';
    const mode = params.mode === 'reverse' ? 'reverse' : 'upper';
    return { mode, result: mode === 'reverse' ? service.reverse(text) : service.uppercase(text) };
  });
  ctx.registerMethod('stats', (params) => service.stats(params.text));
  ctx.registerMethod('info', () => ({ id: ctx.pluginId, provides: ['eta.sample.text'] }));
}
