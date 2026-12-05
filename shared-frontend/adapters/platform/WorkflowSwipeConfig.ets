import { WorkflowDefinition, WorkflowStep } from '../utils/WorkflowTypes';

interface SwipeViewport {
  width: number;
  height: number;
  densityDpi: number;
}

interface SwipeDisplayProfiles {
  standard: SwipeViewport;
  detailed: SwipeViewport;
}

export class WorkflowSwipeConfig {
  private static displays: SwipeDisplayProfiles | undefined;

  static initialize(raw: string): void {
    WorkflowSwipeConfig.displays = JSON.parse(raw) as SwipeDisplayProfiles;
  }

  static targetPackage(steps: WorkflowStep[]): string {
    return steps.find((step: WorkflowStep): boolean => (step.package_name?.trim() || '').length > 0)
      ?.package_name?.trim() || '';
  }

  static prepare(definition: WorkflowDefinition): boolean {
    const displays = WorkflowSwipeConfig.displays;
    if (displays === undefined) { return false; }
    const target = WorkflowSwipeConfig.targetPackage(definition.steps);
    const viewport = target === 'me.ele' ? displays.detailed : displays.standard;
    return WorkflowSwipeConfig.prepareSteps(definition.steps, viewport, target === 'com.tencent.mm');
  }

  private static prepareSteps(steps: WorkflowStep[], viewport: SwipeViewport, wechat: boolean): boolean {
    let changed = false;
    for (const step of steps) {
      if (step.type === 'gui_action' && step.action === 'swipe') {
        changed = WorkflowSwipeConfig.prepareStep(step, viewport, wechat) || changed;
      }
      if (step.steps) { changed = WorkflowSwipeConfig.prepareSteps(step.steps, viewport, wechat) || changed; }
      if (step.then_steps) { changed = WorkflowSwipeConfig.prepareSteps(step.then_steps, viewport, wechat) || changed; }
      if (step.else_steps) { changed = WorkflowSwipeConfig.prepareSteps(step.else_steps, viewport, wechat) || changed; }
    }
    return changed;
  }

  private static prepareStep(step: WorkflowStep, viewport: SwipeViewport, wechat: boolean): boolean {
    const direction = step.direction?.trim().toLowerCase();
    const vertical = direction === 'up' || direction === 'down';
    if (!vertical && direction !== 'left' && direction !== 'right') { return false; }
    const chatBounds = wechat && vertical;
    const width = viewport.width;
    const height = viewport.height;
    const densityDpi = viewport.densityDpi;
    const basis = `v1:${width}x${height}@${densityDpi}:${chatBounds ? 'chat' : 'window'}:${direction}`;
    if (step.swipe_basis === basis &&
      WorkflowSwipeConfig.inRange(step.start_x, 0, width - 1) && WorkflowSwipeConfig.inRange(step.end_x, 0, width - 1) &&
      WorkflowSwipeConfig.inRange(step.start_y, 0, height - 1) && WorkflowSwipeConfig.inRange(step.end_y, 0, height - 1) &&
      WorkflowSwipeConfig.inRange(step.duration_ms, 550, 1600)) { return false; }

    // Estimate the normal chat body between the title and composer and drag halfway across it for overlap.
    const top = chatBounds ? Math.floor(height * 84 / 999) : 0;
    const bottom = chatBounds ? Math.floor(height * 915 / 999) : height;
    const span = vertical ? bottom - top : width;
    const near = Math.floor(span / 4);
    const far = span - 1 - near;
    const forward = direction === 'down' || direction === 'right';
    const start = forward ? near : far;
    const end = forward ? far : near;
    step.start_x = vertical ? Math.floor(width / 2) : start;
    step.start_y = vertical ? top + start : Math.floor(height / 2);
    step.end_x = vertical ? Math.floor(width / 2) : end;
    step.end_y = vertical ? top + end : Math.floor(height / 2);
    step.duration_ms = Math.max(550, Math.min(1600, Math.round((far - near) * 160_000 / densityDpi / 420)));
    step.swipe_basis = basis;
    return true;
  }

  private static inRange(value: number | undefined, min: number, max: number): boolean {
    return value !== undefined && Number.isInteger(value) && value >= min && value <= max;
  }

  static templateSteps(steps: WorkflowStep[]): string {
    const copy = JSON.parse(JSON.stringify(steps)) as WorkflowStep[];
    WorkflowSwipeConfig.clearSavedValues(copy);
    return JSON.stringify(copy);
  }

  static clearSavedValues(steps: WorkflowStep[]): void {
    for (const step of steps) {
      if (step.type === 'gui_action' && step.action === 'swipe' && step.swipe_basis !== undefined) {
        step.swipe_basis = undefined;
        step.start_x = undefined;
        step.start_y = undefined;
        step.end_x = undefined;
        step.end_y = undefined;
        step.duration_ms = undefined;
      }
      if (step.steps) { WorkflowSwipeConfig.clearSavedValues(step.steps); }
      if (step.then_steps) { WorkflowSwipeConfig.clearSavedValues(step.then_steps); }
      if (step.else_steps) { WorkflowSwipeConfig.clearSavedValues(step.else_steps); }
    }
  }
}
