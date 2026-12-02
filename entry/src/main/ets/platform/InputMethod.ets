import Bridge from '@arkui-x.bridge';
class InputMethodController {
  async stopInputSession(): Promise<boolean> {
    return await Bridge.createBridge('ClawMatePlatform').callMethod('hideKeyboard') as boolean;
  }
}
export class inputMethod {
  static getController(): InputMethodController { return new InputMethodController(); }
}
