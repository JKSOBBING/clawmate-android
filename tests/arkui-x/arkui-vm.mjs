import { runInNewContext } from 'node:vm';

// The ArkUI runtime supplies these globals when a page builds its dialog options.
export function runInArkUIContext(source, context, ...options) {
  return runInNewContext(source, {
    $r: name => name,
    DialogAlignment: { Center: 'center' },
    ShadowStyle: { OUTER_DEFAULT_MD: 'medium' },
    ...context
  }, ...options);
}
