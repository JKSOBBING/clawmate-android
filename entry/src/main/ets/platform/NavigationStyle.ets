import { AppTheme } from '../utils/AppTheme';
import { MainTabIndex, mainTabIcon, mainTabLabel } from '../pages/main/MainTabConfig';
export const TAB_BAR_HEIGHT: number = 64;
export const TAB_BAR_BOTTOM_MARGIN: number = 12;
export const TAB_BAR_SIDE_MARGIN: number = 20;
export const MAIN_NAVIGATION_INSET: number = TAB_BAR_HEIGHT + TAB_BAR_BOTTOM_MARGIN + 12;
export class NavigationStyle {
  static tabIconResource(icon: string): Resource {
    if (icon === 'tab_home') {
      return $r('app.media.tab_home');
    }
    if (icon === 'tab_summary') {
      return $r('app.media.tab_summary');
    }
    if (icon === 'tab_chat') {
      return $r('app.media.tab_chat');
    }
    if (icon === 'tab_task') {
      return $r('app.media.tab_task');
    }
    if (icon === 'tab_mine') {
      return $r('app.media.tab_mine');
    }
    return $r('app.media.tab_home');
  }
  static tabBarStyle(index: MainTabIndex): BottomTabBarStyle {
    return BottomTabBarStyle.of(NavigationStyle.tabIconResource(mainTabIcon(index)), mainTabLabel(index))
      .layoutMode(LayoutMode.VERTICAL)
      .labelStyle({
        font: { size: 12, weight: FontWeight.Medium },
        selectedColor: AppTheme.text('#5B5CE2'),
        unselectedColor: AppTheme.text('#747B87'),
        maxLines: 1
      })
      .iconStyle({ selectedColor: AppTheme.text('#5B5CE2'), unselectedColor: AppTheme.text('#747B87') })
      .padding({ left: 2, right: 2, top: 6, bottom: 6 });
  }
}
