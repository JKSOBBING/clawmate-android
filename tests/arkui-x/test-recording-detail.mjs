import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
import { runInNewContext } from 'node:vm';

const source = readFileSync(new URL('../../entry/src/main/ets/pages/recording/RecordingDetailPanel.ets', import.meta.url), 'utf8');
function extract(name) {
  const start = source.search(new RegExp('^  private (?:async )?' + name + '\\(', 'm'));
  assert.ok(start >= 0, name);
  const declaration = source.slice(start);
  const oneLine = declaration.split('\n')[0];
  return oneLine.endsWith(' }') ? oneLine : declaration.slice(0, declaration.indexOf('\n  }') + 4);
}
const names = ['isCurrent', 'isLive', 'audioId', 'active', 'totalDuration', 'seekMinimum', 'seekMaximum',
  'readPlayback', 'segments', 'visibleTurns', 'hasMoreTurns', 'changePosition'];
let polls = 0;
const emptyPlayback = () => ({ v: 1, state: 'idle', id: '', audioId: '', position: 0, duration: 0, error: '' });
const program = 'class Panel {\n' + names.map(extract).join('\n') + '\n}; Panel';
const Panel = runInNewContext(stripTypeScriptTypes(program), {
  ALL_SPEAKERS: '*', emptyPlayback, setTimeout() { return ++polls; },
  SliderChangeMode: { Begin: 0, Moving: 1, End: 2 }
});
const segments = Array.from({ length: 100 }, (_, index) => ({
  text: 'line-' + index, speaker: index % 2 ? 'different' : 'chosen', start: index, end: index + 1
}));
const seekCalls = [];
const panel = Object.assign(new Panel(), {
  mounted: true, epoch: 1, speaker: 'chosen', visible: 12, playerBusy: false,
  meeting: { id: 'selected-recording', document_audio: { duration: 310 },
    document: { audio_id: 'selected-audio', segments } },
  capture: { streaming: false, finals: [] }, playback: emptyPlayback(),
  canSeek: () => true,
  runPlayer: async callback => { await callback(); },
  api: { seekPlayback: async (...arguments_) => { seekCalls.push(arguments_); return true; } }
});
assert.equal(panel.visibleTurns().length, 12);
assert.equal(panel.visibleTurns()[1].key, '2/2');
assert.equal(panel.hasMoreTurns(), true);
panel.capture = { streaming: true, mid: 'other-recording', finals: [{ text: 'unrelated', speaker: 'chosen' }] };
assert.equal(panel.visibleTurns().length, 12);
panel.capture.mid = 'selected-recording';
assert.equal(panel.visibleTurns()[0].segment.text, 'unrelated');
assert.equal(panel.hasMoreTurns(), false);

let completeFirst;
panel.api.playbackState = () => new Promise(resolve => { completeFirst = resolve; });
const pending = panel.readPlayback(1);
panel.epoch = 2;
completeFirst({ ...emptyPlayback(), state: 'playing', id: 'selected-recording', audioId: 'selected-audio', position: 25 });
await pending;
assert.equal(panel.playback.state, 'idle');
assert.equal(polls, 0);
panel.api.playbackState = async () => ({
  ...emptyPlayback(), state: 'playing', id: 'different-recording', audioId: 'selected-audio', position: 50, duration: 310
});
await panel.readPlayback(2);
assert.equal(panel.playback.state, 'idle');
assert.equal(polls, 0);
panel.api.playbackState = async () => ({
  ...emptyPlayback(), state: 'paused', id: 'selected-recording', audioId: 'selected-audio', position: 25, duration: 310
});
await panel.readPlayback(2);
assert.equal(panel.playback.position, 25);
assert.equal(polls, 0);
Object.assign(panel, { segmentKey: '24/24', segmentStart: 24, segmentEnd: 36 });
assert.equal(panel.seekMinimum(), 24);
assert.equal(panel.seekMaximum(), 36);
panel.changePosition(28, 1);
assert.equal(panel.previewPosition, 28);
assert.deepEqual(seekCalls, []);
panel.changePosition(28, 2);
assert.deepEqual(seekCalls, [['selected-recording', 'selected-audio', 28]]);
console.log('PASS recording detail filters and pages turns, ignores stale native playback, and seeks only the current audio');
