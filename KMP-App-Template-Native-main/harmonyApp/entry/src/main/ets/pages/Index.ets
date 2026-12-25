import { scanBarcode, scanCore } from '@kit.ScanKit';
import { common } from '@kit.AbilityKit';
import { UpdateOptions, updateOptions, saveOptions, Server, restoreServer, rememberServer, forgetServer, readPageSize, savePageSize } from '../data/Store';
import { image } from '@kit.ImageKit';
import { window } from '@kit.ArkUI';
import { VERSION, Release, updateOrigin, checkRelease, Ticket, FileItem, ClientError, scanTicket, submit, poll, listFiles, previewText, previewImage, saveFile } from '../data/Client';

interface Folder {
  item: FileItem;
  parentPage: number;
}

const SORT_KEYS: string[] = ['name', 'modified', 'size', 'type'];
const PAGE_SIZES: number[] = [0, 20, 50, 100];
const PAGE_LABELS: string[] = ['不分页', '20 项/页', '50 项/页', '100 项/页'];
const SORT_LABELS: string[] = ['名称', '时间', '大小', '类型'];

function detail(file: FileItem): string {
  if (file.type === 'folder') {
    return file.permission === 'readwrite' || file.permission === 'admin' ? '文件夹 · 读写' : '文件夹 · 只读';
  }
  let size = file.size;
  let unit = 0;
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  while (size >= 1024 && unit < units.length - 1) {
    size /= 1024;
    unit++;
  }
  return size.toFixed(unit === 0 ? 0 : 1) + ' ' + units[unit] + ' · ' + new Date(file.modifiedTime).toLocaleDateString();
}

@Entry
@Component
struct Index {
  @State private name: string = '鸿蒙设备';
  @State private serverName: string = '';
  @State private ticket: Ticket | undefined = undefined;
  @State private waiting: boolean = false;
  @State private busy: boolean = false;
  @State private notice: string = '';
  @State private entries: FileItem[] = [];
  @State private trail: Folder[] = [];
  @State private current: FileItem | undefined = undefined;
  @State private text: string = '';
  @State private picture: image.PixelMap | undefined = undefined;
  @State private page: number = 1;
  @State private pageSize: number = 50;
  @State private pages: number = 1;
  @State private total: number = 0;
  @State private sort: number = 0;
  @State private desc: boolean = false;
  private server?: Server;
  private pollTimer: number = -1;
  private attempt: number = 0;
  private scroller: Scroller = new Scroller();
  private listVisible: boolean = false;

  @State private updates: UpdateOptions = new UpdateOptions();
  @State private expanded: boolean = false;
  @State private channel: string = '';
  @State private checking: boolean = false;
  @State private ready: boolean = false;
  @State private release: Release | undefined = undefined;
  @State private updateMessage: string = '';

  private async loadOptions(): Promise<void> {
    try {
      this.updates = await updateOptions();
      this.channel = this.updates.channel;
      this.ready = true;
      await this.check(false);
    } catch {
      this.updateMessage = '读取更新设置失败';
    }
  }

  private async configure(enabled: boolean, channel: string, skip: string): Promise<void> {
    const next = new UpdateOptions();
    if (channel) {
      try {
        updateOrigin(channel);
      } catch {
        this.updateMessage = '请输入有效的 HTTPS 清单地址';
        return;
      }
    }
    next.enabled = enabled;
    next.channel = channel;
    next.skipped = skip;
    next.last = channel === this.updates.channel ? this.updates.last : 0;
    this.checking = true;
    try {
      await saveOptions(next);
      this.updates = next;
      this.channel = channel;
      this.release = undefined;
      this.updateMessage = skip ? '已跳过此版' : '已保存';
    } catch {
      this.updateMessage = '保存更新设置失败';
      return;
    } finally {
      this.checking = false;
    }
    await this.check(false);
  }

  private async check(manual: boolean): Promise<void> {
    const age = Date.now() - this.updates.last;
    if (!this.ready || this.checking || (!manual && (!this.updates.enabled || (age >= 0 && age < 86400000)))) {
      return;
    }
    this.checking = true;
    try {
      this.updates.last = Date.now();
      await saveOptions(this.updates);
      const result = await checkRelease(this.updates.channel);
      this.release = result && (manual || result.version !== this.updates.skipped) ? result : undefined;
      this.updateMessage = result ? (this.release ? '发现新版本' : '已跳过此版') : '已是最新版本';
    } catch {
      this.updateMessage = '更新源暂不可用';
    } finally {
      this.checking = false;
    }
  }

  onPageShow(): void {
    this.check(false);
  }

  aboutToAppear(): void {
    this.loadOptions();
    this.run(async () => {
      try {
        const size = await readPageSize();
        if (PAGE_SIZES.includes(size)) {
          this.pageSize = size;
        }
      } catch {
        this.pageSize = 50;
      }
      this.server = await restoreServer();
      if (this.server) {
        this.serverName = this.server.name;
        await this.load([], 1);
      }
    });
  }

  aboutToDisappear(): void {
    this.cancelPair();
    this.picture = undefined;
  }

  onBackPress(): boolean {
    if (this.ticket || this.current || this.trail.length || this.busy) {
      this.back();
      return true;
    }
    return false;
  }

  private async run(action: () => Promise<void>): Promise<void> {
    if (this.busy) {
      return;
    }
    this.busy = true;
    this.notice = '';
    try {
      await action();
    } catch (error) {
      if (error instanceof ClientError) {
        this.notice = error.message;
        if (error.revoked) {
          await this.disconnect();
        }
      } else {
        this.notice = '操作未完成，请检查设备权限、存储空间和网络';
      }
    } finally {
      this.busy = false;
    }
  }

  private async disconnect(): Promise<void> {
    this.server = undefined;
    this.serverName = '';
    this.entries = [];
    this.trail = [];
    this.current = undefined;
    this.text = '';
    this.picture = undefined;
    try {
      await forgetServer();
    } catch {
      this.notice = '未能清除本机凭据，请在服务器端撤销授权';
    }
  }

  private cancelPair(): void {
    this.attempt++;
    clearTimeout(this.pollTimer);
    this.ticket = undefined;
    this.waiting = false;
  }

  private async scan(): Promise<void> {
    let value = '';
    try {
      const context = this.getUIContext().getHostContext() as common.UIAbilityContext;
      const result = await scanBarcode.startScanForResult(context,
        { scanTypes: [scanCore.ScanType.QR_CODE], enableAlbum: true });
      value = result.originalValue;
    } catch {
      this.notice = '未完成扫码';
      return;
    }
    this.ticket = scanTicket(value);
  }

  private async pair(): Promise<void> {
    const target = this.ticket;
    if (!target) {
      return;
    }
    const attempt = ++this.attempt;
    const requestId = await submit(target, this.name);
    if (attempt !== this.attempt) {
      return;
    }
    this.waiting = true;
    this.schedule(target, requestId, attempt);
  }

  // 串行轮询，取消后忽略仍在传输中的旧请求。
  private schedule(target: Ticket, id: string, attempt: number): void {
    this.pollTimer = setTimeout(async () => {
      try {
        const server = await poll(target, id);
        if (attempt !== this.attempt) {
          return;
        }
        if (!server) {
          this.schedule(target, id, attempt);
          return;
        }
        this.cancelPair();
        await this.run(async () => {
          await rememberServer(server);
          this.server = server;
          this.serverName = server.name;
          await this.load([], 1);
        });
      } catch (error) {
        if (attempt === this.attempt) {
          this.cancelPair();
          this.notice = error instanceof ClientError ? error.message : '读取审批状态失败';
        }
      }
    }, 2000);
  }

  private async load(trail: Folder[], page: number, sort: number = this.sort, desc: boolean = this.desc,
    pageSize: number = this.pageSize): Promise<void> {
    const server = this.server;
    if (!server) {
      return;
    }
    const dir = trail.length ? trail[trail.length - 1].item : undefined;
    let result = await listFiles(server, dir, page, SORT_KEYS[sort], desc, pageSize);
    if (page > result.totalPages) {
      result = await listFiles(server, dir, result.totalPages, SORT_KEYS[sort], desc, pageSize);
    }
    const protect = result.items.some((entry: FileItem) => entry.rights?.protectScreen === true);
    if (protect) {
      try {
        const context = this.getUIContext().getHostContext() as common.UIAbilityContext;
        const mainWindow = await window.getLastWindow(context);
        await mainWindow.setWindowPrivacyMode(true);
      } catch {
        throw new ClientError('当前窗口不支持隐私保护，不能展示受限内容');
      }
    }
    const sizeChanged = this.pageSize !== pageSize;
    if (sizeChanged || sort !== this.sort || desc !== this.desc) {
      trail = trail.map((entry: Folder): Folder => {
        return { item: entry.item, parentPage: 1 };
      });
    }
    this.pageSize = pageSize;
    this.entries = result.items;
    this.sort = sort;
    this.desc = desc;
    this.page = result.page;
    this.pages = result.totalPages;
    this.total = result.total;
    this.trail = trail;
    if (this.listVisible && this.entries.length) {
      this.scroller.scrollToIndex(0);
    }
    if (sizeChanged) {
      await savePageSize(pageSize);
    }
  }

  private back(): void {
    if (this.busy) {
      return;
    }
    this.notice = '';
    if (this.ticket) {
      this.cancelPair();
    } else if (this.current) {
      this.current = undefined;
      this.text = '';
      this.picture = undefined;
    } else if (this.trail.length) {
      const page = this.trail[this.trail.length - 1].parentPage;
      this.run(() => this.load(this.trail.slice(0, -1), page));
    }
  }

  private async open(item: FileItem): Promise<void> {
    if (item.type === 'folder') {
      const next: Folder = { item: item, parentPage: this.page };
      await this.load(this.trail.concat([next]), 1);
      return;
    }
    this.current = item;
    if (item.rights?.preview === false) {
      this.text = '管理员未授权预览';
      return;
    }
    if (this.server && /\.(png|jpe?g|webp|gif|bmp)$/i.test(item.name)) {
      const context = this.getUIContext().getHostContext() as common.UIAbilityContext;
      this.picture = await previewImage(context, this.server, item);
      return;
    }
    if (this.server && /\.(txt|md|csv|log|json|xml|yaml|yml|ini)$/i.test(item.name)) {
      const preview = await previewText(this.server, item);
      this.text = preview.text + (preview.truncated ? '\n…（仅显示部分内容）' : '');
      if (!this.text) {
        this.notice = '文件内容为空';
      }
    }
  }

  private async download(item: FileItem): Promise<void> {
    if (this.server) {
      const context = this.getUIContext().getHostContext() as common.UIAbilityContext;
      if (item.rights?.download === false) {
        throw new ClientError('没有下载权限');
      }
      if (item.rights?.requireApproval) {
        this.notice = '正在等待管理员批准';
      }
      this.notice = await saveFile(context, this.server, item) ? '已保存到所选位置' : '已取消保存';
    }
  }

  @Builder
  private pairing() {
    Scroll() {
      Column({ space: 18 }) {
        Image($r('app.media.lan_icon')).width(78).height(78).margin({ top: 36 })
        Text(this.ticket ? this.ticket.name : '局域文件').fontSize(26).fontWeight(FontWeight.Bold)
          .textAlign(TextAlign.Center)
        if (this.ticket) {
          Text(this.ticket.base).fontSize(15).fontColor($r('sys.color.font_secondary')).copyOption(CopyOptions.LocalDevice)
          if (this.ticket.pin) {
            Text('SHA-256  ' + this.ticket.pin).fontSize(13).fontFamily('monospace')
              .fontColor($r('sys.color.font_secondary')).wordBreak(WordBreak.BREAK_ALL)
          } else {
            Text('系统证书验证').fontSize(14)
          }
          if (this.waiting) {
            LoadingProgress().width(38).height(38)
            Text('等待服务器批准').fontSize(17)
          } else {
            TextInput({ text: this.name, placeholder: '本机名称' }).maxLength(48).onChange((s: string) => { this.name = s; })
            Button('确认配对').width('100%').backgroundColor('#087565').enabled(!this.busy && this.name.trim().length > 0)
              .onClick(() => this.run(() => this.pair()))
          }
          Button(this.waiting ? '停止等待' : '取消').buttonStyle(ButtonStyleMode.TEXTUAL)
            .enabled(!this.busy).onClick(() => this.back())
        } else {
          Button('扫码配对').width('100%').backgroundColor('#087565').enabled(!this.busy)
            .onClick(() => this.run(() => this.scan()))
        }
      }.width('100%').constraintSize({ maxWidth: 460 }).padding(12)
    }.layoutWeight(1).align(Alignment.Top)
  }

  @Builder
  private header() {
    Row({ space: 12 }) {
      if (this.current || this.trail.length) {
        Button({ type: ButtonType.Circle }) {
          SymbolGlyph($r('sys.symbol.chevron_left')).fontSize(19)
        }.buttonStyle(ButtonStyleMode.NORMAL).onClick(() => this.back()).accessibilityText('返回')
      }
      Column({ space: 4 }) {
        Text(this.current ? this.current.name : this.trail.length ? this.trail[this.trail.length - 1].item.name : '共享目录')
          .fontSize(22).fontWeight(FontWeight.Bold).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
        Text(this.serverName).fontSize(14).fontColor($r('sys.color.font_secondary')).maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }.layoutWeight(1).alignItems(HorizontalAlign.Start)
      if (!this.current) {
        Button({ type: ButtonType.Circle }) {
          SymbolGlyph($r('sys.symbol.arrow_clockwise')).fontSize(19)
        }.buttonStyle(ButtonStyleMode.NORMAL).accessibilityText('刷新')
          .onClick(() => this.run(() => this.load(this.trail, this.page)))
        if (!this.trail.length) {
          Button({ type: ButtonType.Circle }) {
            SymbolGlyph($r('sys.symbol.gearshape')).fontSize(19)
          }.buttonStyle(ButtonStyleMode.NORMAL).accessibilityText('更多')
            .bindMenu([{ value: '移除本机配对', action: () => {
              this.getUIContext().showAlertDialog({
                title: '移除本机配对？', message: '再次访问需要重新扫码。',
                primaryButton: { value: '取消', action: () => {} },
                secondaryButton: { value: '移除', action: () => { this.run(() => this.disconnect()); } }
              });
            } }])
        }
      }
    }.width('100%').padding({ top: 12, bottom: 12 }).enabled(!this.busy)
  }

  @Builder
  private browser() {
    Row({ space: 8 }) {
      Text(this.total.toString() + ' 项').layoutWeight(1).fontColor($r('sys.color.font_secondary')).fontSize(14)
      Select([{ value: '名称' }, { value: '时间' }, { value: '大小' }, { value: '类型' }])
        .selected(this.sort).value(SORT_LABELS[this.sort])
        .onSelect((index: number) => this.run(() => this.load(this.trail, 1, index)))
      Button({ type: ButtonType.Circle }) {
        SymbolGlyph(this.desc ? $r('sys.symbol.arrow_down') : $r('sys.symbol.arrow_up')).fontSize(17)
      }.buttonStyle(ButtonStyleMode.NORMAL).accessibilityText(this.desc ? '降序' : '升序')
        .onClick(() => this.run(() => this.load(this.trail, 1, this.sort, !this.desc)))
    }.width('100%').enabled(!this.busy)
    List({ scroller: this.scroller }) {
      if (this.entries.length === 0 && !this.busy && !this.notice) {
        ListItem() {
          Text('暂无文件或共享目录').fontColor($r('sys.color.font_secondary')).margin({ top: 36 })
        }
      }
      ForEach(this.entries, (item: FileItem) => {
        ListItem() {
          Row({ space: 14 }) {
            SymbolGlyph(item.type === 'folder' ? $r('sys.symbol.folder_fill') : $r('sys.symbol.doc'))
              .fontSize(28).fontColor([item.type === 'folder' ? '#D6A035' : '#319987'])
            Column({ space: 5 }) {
              Text(item.name).fontSize(16).maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
              Text(detail(item)).fontSize(13).fontColor($r('sys.color.font_secondary'))
            }.layoutWeight(1).alignItems(HorizontalAlign.Start)
            SymbolGlyph($r('sys.symbol.chevron_right')).fontSize(14).fontColor([$r('sys.color.font_secondary')])
          }.width('100%').padding({ top: 15, bottom: 15 })
        }.onClick(() => this.run(() => this.open(item)))
      }, (item: FileItem) => JSON.stringify(item))
    }.width('100%').layoutWeight(1).divider({ strokeWidth: 0.5, color: $r('sys.color.comp_divider') })
      .onAppear(() => { this.listVisible = true; })
      .onDisAppear(() => { this.listVisible = false; })
    Row({ space: 6 }) {
      Select([{ value: PAGE_LABELS[0] }, { value: PAGE_LABELS[1] }, { value: PAGE_LABELS[2] }, { value: PAGE_LABELS[3] }])
        .selected(PAGE_SIZES.indexOf(this.pageSize)).value(PAGE_LABELS[PAGE_SIZES.indexOf(this.pageSize)])
        .onSelect((index: number) => this.run(() => this.load(this.trail, 1, this.sort, this.desc, PAGE_SIZES[index])))
      if (this.pages > 1) {
        Button({ type: ButtonType.Circle }) {
          SymbolGlyph($r('sys.symbol.chevron_left')).fontSize(16)
        }.buttonStyle(ButtonStyleMode.NORMAL).accessibilityText('上一页').enabled(this.page > 1)
          .onClick(() => this.run(() => this.load(this.trail, this.page - 1)))
        Text(this.page.toString() + ' / ' + this.pages.toString()).fontSize(14).layoutWeight(1).textAlign(TextAlign.Center)
        Button({ type: ButtonType.Circle }) {
          SymbolGlyph($r('sys.symbol.chevron_right')).fontSize(16)
        }.buttonStyle(ButtonStyleMode.NORMAL).accessibilityText('下一页').enabled(this.page < this.pages)
          .onClick(() => this.run(() => this.load(this.trail, this.page + 1)))
      }
    }.width('100%').enabled(!this.busy)
  }

  @Builder
  private file(item: FileItem) {
    Text(detail(item)).width('100%').fontSize(14).fontColor($r('sys.color.font_secondary'))
    if (this.picture) {
      Image(this.picture).width('100%').layoutWeight(1).objectFit(ImageFit.Contain)
    } else {
      Scroll() {
        Text(this.text || item.path).width('100%').fontSize(15).copyOption(item.rights?.protectScreen ? CopyOptions.None : CopyOptions.LocalDevice)
      }.align(Alignment.TopStart).layoutWeight(1).margin({ top: 18, bottom: 16 })
    }
    if (item.rights?.protectScreen) {
      Text((item.rights?.watermark ?? '') + ' · ' + new Date().toLocaleString()).fontSize(12)
    }
    Button(item.rights?.requireApproval ? '申请下载' : '另存为').width('100%').backgroundColor('#087565')
      .enabled(!this.busy && item.rights?.download !== false)
      .onClick(() => this.run(() => this.download(item)))
  }

  build() {
    Column() {
      if (this.serverName) {
        this.header()
      }
      if (!this.current) {
        Button(this.release ? '可更新至 ' + this.release.version : '版本更新 · ' + VERSION)
          .backgroundColor(Color.Transparent).fontColor('#319987').onClick(() => this.expanded = !this.expanded)
        if (this.expanded) {
          Column({ space: 6 }) {
            Row({ space: 10 }) {
              Text('每天自动检查')
              Toggle({ type: ToggleType.Switch, isOn: this.updates.enabled })
                .onChange((value: boolean) => this.configure(value, this.updates.channel, this.updates.skipped))
            }
            TextInput({ text: this.channel, placeholder: 'HTTPS 清单，留空使用官方渠道' })
              .onChange((value: string) => this.channel = value)
            Row({ space: 8 }) {
              Button('保存渠道').enabled(this.channel !== this.updates.channel)
                .onClick(() => this.configure(this.updates.enabled, this.channel.trim(), ''))
              Button('立即检查').enabled(this.channel === this.updates.channel).onClick(() => this.check(true))
              if (this.release) {
                Button('跳过此版').onClick(() => this.configure(this.updates.enabled, this.updates.channel,
                  this.release?.version ?? ''))
              }
            }
            Text(this.updateMessage).fontSize(13)
            if (this.release) {
              Text(this.release.url).fontSize(14).copyOption(CopyOptions.LocalDevice)
            }
          }.enabled(!this.checking && this.ready)
        }
      }
      if (this.busy) {
        LoadingProgress().width(24).height(24).color('#319987')
      }
      if (this.notice) {
        Text(this.notice).fontSize(15).fontColor($r('sys.color.font_secondary')).padding({ top: 10, bottom: 10 })
      }
      if (!this.serverName) {
        this.pairing()
      } else if (this.current) {
        this.file(this.current)
      } else {
        this.browser()
      }
    }.width('100%').height('100%').padding({ left: 18, right: 18, bottom: 14 })
      .backgroundColor($r('sys.color.background_primary'))
  }
}
