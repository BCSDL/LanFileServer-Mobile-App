import { rcp } from '@kit.RemoteCommunicationKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import { fileIo as fs, picker } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { image } from '@kit.ImageKit';
import { util } from '@kit.ArkTS';
import { readTicket, approvedToken, authorizationStatus } from 'liblanbridge.so';
import { Server, clientId } from './Store';

export interface Ticket {
  id: string;
  name: string;
  base: string;
  pin: string;
  code: string;
  expires: number;
}

interface PairRequest {
  clientId: string;
  clientName: string;
  pairCode: string;
}

interface Reply {
  requestId: string;
  status: string;
}

export interface FileRights {
  preview: boolean;
  download: boolean;
  requireApproval: boolean;
  protectScreen: boolean;
  watermark: string;
}

export interface FileItem {
  rights?: FileRights;
  name: string;
  path: string;
  rootId: string;
  type: string;
  size: number;
  modifiedTime: number;
  permission: string;
}

export interface FilePage {
  items: FileItem[];
  page: number;
  total: number;
  totalPages: number;
}

export interface Preview {
  text: string;
  truncated: boolean;
}

export class ClientError extends Error {
  revoked: boolean;

  constructor(message: string, revoked: boolean = false) {
    super(message);
    this.revoked = revoked;
  }
}

export function scanTicket(value: string): Ticket {
  const json = readTicket(value);
  if (!json) {
    throw new ClientError('不是有效的 HTTPS 设备配对码');
  }
  const ticket = JSON.parse(json) as Ticket;
  checkExpiry(ticket);
  return ticket;
}

function checkExpiry(ticket: Ticket): void {
  if (ticket.expires <= Date.now()) {
    throw new ClientError('二维码已过期，请在服务器上重新生成');
  }
}

/** 仅自签名模式使用此回调。匹配的是叶证书完整 DER 字节的 SHA-256。 */
async function validPin(chain: rcp.ValidationContext, pin: string): Promise<boolean> {
  if (!chain.x509Certs.length || !/^[a-f0-9]{64}$/.test(pin)) {
    return false;
  }
  if (canIUse('SystemCapability.Security.CryptoFramework.MessageDigest')) {
    try {
      const der = await chain.x509Certs[0].getEncoded();
      const sha = cryptoFramework.createMd('SHA256');
      await sha.update({ data: der.data });
      const digest = (await sha.digest()).data;
      let hex = '';
      for (let i = 0; i < digest.length; i++) {
        hex += digest[i].toString(16).padStart(2, '0');
      }
      return hex === pin;
    } catch {
      return false;
    }
  }
  return false;
}

function failHttp(status: number, paired: boolean): void {
  const auth = authorizationStatus(status);
  if (auth === 401 && paired) {
    throw new ClientError('授权已失效，请重新配对', true);
  }
  if (auth === 403) {
    throw new ClientError('没有访问权限，已保留配对');
  }
  if (status === 429) {
    throw new ClientError('请求过于频繁，请稍后重试');
  }
  if (status === 400 && !paired) {
    throw new ClientError('配对码已被使用或过期');
  }
  if (status === 404) {
    throw new ClientError(paired ? '文件或目录不存在' : '配对请求不存在');
  }
  throw new ClientError('服务器返回 HTTP ' + status.toString());
}

/** 不携带配对凭据跳转到另一个地址；大文件由系统直接写入沙箱。 */
const OFFICIAL = 'https://raw.githubusercontent.com/BCSDL/LanFileServer-Mobile-App/main/KMP-App-Template-Native-main/harmonyApp/updates.json';
export const VERSION = '0.2.1';

export interface Release {
  version: string;
  url: string;
}

export function updateOrigin(url: string): string {
  if (url.length > 400 || !/^https:\/\/[a-zA-Z0-9.-]+(\/[a-zA-Z0-9._~\/-]*)?$/.test(url)) {
    throw new Error('无效的 HTTPS 更新地址');
  }
  return 'https://' + url.split('/')[2];
}

export async function checkRelease(channel: string): Promise<Release | undefined> {
  const feed = channel || OFFICIAL;
  const origin = updateOrigin(feed);
  const text = await request(origin, '', feed.substring(origin.length) || '/');
  if (text.length > 131072) {
    throw new Error('更新清单过大');
  }
  const release = JSON.parse(text) as Release;
  if (typeof release.version !== 'string' || typeof release.url !== 'string' ||
    !/^(0|[1-9][0-9]{0,5})(\.(0|[1-9][0-9]{0,5})){2}$/.test(release.version) ||
    (channel ? updateOrigin(release.url) !== origin :
      release.url !== 'https://github.com/BCSDL/LanFileServer-Mobile-App/releases')) {
    throw new Error('无效的更新清单');
  }
  const next = release.version.split('.');
  const current = VERSION.split('.');
  for (let i = 0; i < next.length; i++) {
    if (next[i] !== current[i]) {
      return Number(next[i]) > Number(current[i]) ? release : undefined;
    }
  }
  return undefined;
}

async function request(base: string, pin: string, path: string, token: string = '',
  body: string = '', destination: string = '', approval: string = ''): Promise<string> {
  let rejected = false;
  const security: rcp.SecurityConfiguration = { remoteValidation: 'system' };
  if (pin) {
    security.remoteValidation = async (chain: rcp.ValidationContext): Promise<boolean> => {
      rejected = !(await validPin(chain, pin));
      return !rejected;
    };
  }
  let session: rcp.Session | undefined = undefined;
  try {
    session = rcp.createSession({
      requestConfiguration: {
        security: security,
        transfer: { autoRedirect: false, timeout: { connectMs: 5000, transferMs: destination ? 600000 : 15000 } }
      }
    });
    const headers: rcp.RequestHeaders = {};
    if (token) {
      headers.authorization = 'Bearer ' + token;
    }
    if (approval) {
      headers['x-lfs-approval'] = approval;
    }
    if (body) {
      headers['content-type'] = 'application/json';
    }
    const req = new rcp.Request(base + path, body ? 'POST' : 'GET', headers, body || undefined);
    if (destination) {
      req.destination = { kind: 'file', file: destination, keepLocal: false };
    }
    const res = await session.fetch(req);
    if (path.startsWith('/api/download-requests?')) {
      if (res.statusCode === 204 && approval) {
        return 'approved';
      }
      const id = res.headers['x-lfs-approval'] ?? res.headers['X-LFS-Approval'];
      if (res.statusCode === 202 && typeof id === 'string' && id.length > 0) {
        return id;
      }
      if (res.statusCode !== 401) {
        throw new ClientError('未获批准或文件已更改，请刷新');
      }
    }
    if (res.statusCode !== 200) {
      failHttp(res.statusCode, token.length > 0);
    }
    return destination ? '' : res.toString() ?? '';
  } catch (err) {
    if (err instanceof ClientError) {
      throw err;
    }
    throw new ClientError(rejected ? '服务器证书与配对码不符' : 'HTTPS 连接失败，请检查网络和服务器证书');
  } finally {
    session?.close();
  }
}

export async function submit(ticket: Ticket, name: string): Promise<string> {
  checkExpiry(ticket);
  const body: PairRequest = { clientId: await clientId(), clientName: name.trim(), pairCode: ticket.code };
  const reply = JSON.parse(await request(ticket.base, ticket.pin, '/api/pair/request', '',
    JSON.stringify(body))) as Reply;
  if (!reply.requestId) {
    throw new ClientError('服务器未返回配对编号');
  }
  return reply.requestId;
}

export async function poll(ticket: Ticket, id: string): Promise<Server | undefined> {
  checkExpiry(ticket);
  const json = await request(ticket.base, ticket.pin, '/api/pair/status?requestId=' + encodeURIComponent(id));
  const reply = JSON.parse(json) as Reply;
  if (reply.status === 'pending') {
    return undefined;
  }
  if (reply.status === 'denied' || reply.status === 'expired') {
    throw new ClientError(reply.status === 'denied' ? '服务器拒绝了配对' : '配对请求已过期');
  }
  const token = approvedToken(json, id, ticket.id);
  if (!token) {
    throw new ClientError('审批信息与当前服务器或请求不匹配');
  }
  return { id: ticket.id, name: ticket.name, base: ticket.base, pin: ticket.pin, token: token };
}

function locationQuery(item: FileItem): string {
  return 'rootId=' + encodeURIComponent(item.rootId) + '&path=' + encodeURIComponent(item.path);
}

export async function listFiles(server: Server, dir: FileItem | undefined, page: number,
  sort: string, descending: boolean, pageSize: number): Promise<FilePage> {
  const paging = pageSize > 0 ? 'paged=true&pageSize=' + pageSize.toString() + '&page=' + page.toString() + '&' : '';
  const path = '/api/files?' + paging + 'sort=' + sort +
    '&direction=' + (descending ? 'desc' : 'asc') + (dir ? '&' + locationQuery(dir) : '');
  const body = await request(server.base, server.pin, path, server.token);
  if (pageSize > 0) {
    return JSON.parse(body) as FilePage;
  }
  const items = JSON.parse(body) as FileItem[];
  return { items: items, page: 1, total: items.length, totalPages: 1 };
}

export async function previewText(server: Server, item: FileItem): Promise<Preview> {
  const path = '/api/preview/text?maxChars=16384&' + locationQuery(item);
  return JSON.parse(await request(server.base, server.pin, path, server.token)) as Preview;
}

/** 缓存路径与远端文件名无关，文件传输、解码或选择目录失败时同样清理。 */
async function withFile<T>(context: common.UIAbilityContext, server: Server, item: FileItem,
  endpoint: string, consume: (path: string) => Promise<T>): Promise<T> {
  const path = context.cacheDir + '/lanfile-' + util.generateRandomUUID();
  try {
    let approval = '';
    if (endpoint === '/api/download' && item.rights?.requireApproval) {
      for (let i = 0; i <= 150; ++i) {
        const reply = await request(server.base, server.pin, '/api/download-requests?' + locationQuery(item),
          server.token, '{}', '', approval);
        if (reply === 'approved') {
          break;
        }
        if (i === 150) {
          throw new ClientError('审批等待超时');
        }
        approval = reply;
        await new Promise<void>((resolve) => setTimeout(resolve, 2000));
      }
    }
    await request(server.base, server.pin, endpoint + '?' + locationQuery(item), server.token, '', path, approval);
    if ((await fs.stat(path)).size !== item.size) {
      throw new ClientError('文件大小发生变化，请刷新后重新下载');
    }
    return await consume(path);
  } catch (err) {
    if (err instanceof ClientError) {
      throw err;
    }
    throw new ClientError('文件操作失败，请检查可用空间和保存位置');
  } finally {
    try {
      await fs.unlink(path);
    } catch {
      // 网络失败时目标文件可能尚未创建。
    }
  }
}

export async function saveFile(context: common.UIAbilityContext, server: Server, item: FileItem): Promise<boolean> {
  return withFile<boolean>(context, server, item, '/api/download', async (path: string): Promise<boolean> => {
    try {
      const targets = await new picker.DocumentViewPicker(context).save({ newFileNames: [item.name] });
      if (!targets.length) {
        return false;
      }
      const file = await fs.open(targets[0], fs.OpenMode.WRITE_ONLY | fs.OpenMode.TRUNC);
      try {
        await fs.copyFile(path, file.fd);
      } finally {
        await fs.close(file);
      }
      return true;
    } catch {
      throw new ClientError('未能保存文件，请检查保存位置');
    }
  });
}

export async function previewImage(context: common.UIAbilityContext, server: Server, item: FileItem): Promise<image.PixelMap> {
  if (item.size > 16 * 1024 * 1024) {
    throw new ClientError('图片超过 16 MB，可另存后查看');
  }
  return withFile<image.PixelMap>(context, server, item, '/api/view', async (path: string): Promise<image.PixelMap> => {
    try {
      const source = image.createImageSource(path);
      try {
        const size = (await source.getImageInfo()).size;
        const factor = Math.min(1, 1600 / Math.max(size.width, size.height));
        return await source.createPixelMap({ desiredSize: {
          width: Math.max(1, Math.round(size.width * factor)), height: Math.max(1, Math.round(size.height * factor))
        } });
      } finally {
        await source.release();
      }
    } catch {
      throw new ClientError('无法预览这张图片，可另存后查看');
    }
  });
}
