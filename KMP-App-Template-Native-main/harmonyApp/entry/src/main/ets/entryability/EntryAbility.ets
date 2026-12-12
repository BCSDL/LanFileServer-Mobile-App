import { UIAbility } from '@kit.AbilityKit';
import { window } from '@kit.ArkUI';

export default class EntryAbility extends UIAbility {
  onWindowStageCreate(stage: window.WindowStage): void {
    try {
      stage.loadContent('pages/Index', (error) => {
        if (error.code) {
          console.error('Entry page load failed: ' + error.code.toString());
        }
      });
    } catch {
      console.error('Entry window unavailable');
    }
  }
}
