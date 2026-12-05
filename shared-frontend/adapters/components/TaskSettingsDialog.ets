@Component
export struct TaskSettingsDialog {
  @Prop title: string = '';
  onClose: () => void = (): void => {};
  @BuilderParam contentBuilder: () => void = this.EmptyContent;

  @Builder EmptyContent() {}

  build() {
    Column() {
      // Distribute the space around the card so it sits near two-thirds of the viewport.
      Blank().width('100%').layoutWeight(7).onClick((): void => { this.onClose(); })
      Column({ space: 8 }) {
        Row({ space: 8 }) {
          Text(this.title).fontSize(19).fontWeight(FontWeight.Bold)
            .fontColor($r('app.color.ui_text_primary')).layoutWeight(1)
          Button('×', { type: ButtonType.Circle }).width(44).height(44).padding(0)
            .fontSize(24).fontColor($r('app.color.ui_text_secondary'))
            .backgroundColor($r('app.color.ui_surface_soft')).accessibilityText('关闭' + this.title)
            .onClick((): void => { this.onClose(); })
        }.width('100%')
        this.contentBuilder()
      }.width('90%').constraintSize({ maxWidth: 420 }).padding({ left: 16, right: 16, top: 12, bottom: 16 })
        .backgroundColor($r('app.color.ui_surface')).borderRadius(20).shadow(ShadowStyle.OUTER_DEFAULT_MD)
      Blank().width('100%').layoutWeight(3).onClick((): void => { this.onClose(); })
    }.width('100%').height('100%').padding({ top: 12, bottom: 12 }).backgroundColor('#400A1220')
  }
}
