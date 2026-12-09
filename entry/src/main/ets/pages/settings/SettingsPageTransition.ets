import { router } from '@kit.ArkUI';

interface SettingsDetailRoute {
  slideFromSettings: boolean;
  kind?: string;
}

export const SETTINGS_PAGE_ENTER_DURATION: number = 250;
export const SETTINGS_PAGE_EXIT_DURATION: number = 220;

export function pushSettingsDetail(url: string, kind?: string): Promise<void> {
  const params: SettingsDetailRoute = { slideFromSettings: true, kind: kind };
  return router.pushUrl({ url: url, params: params });
}

export function settingsDetailUsesSlide(): boolean {
  const params = router.getParams() as SettingsDetailRoute | undefined;
  return params?.slideFromSettings === true;
}
