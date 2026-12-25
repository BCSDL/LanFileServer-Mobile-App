import { asset } from '@kit.AssetStoreKit';
import { util } from '@kit.ArkTS';
import { BusinessError } from '@kit.BasicServicesKit';

export interface Server {
  id: string;
  name: string;
  base: string;
  pin: string;
  token: string;
}

function queryFor(alias: string): asset.AssetMap {
  const query: asset.AssetMap = new Map();
  query.set(asset.Tag.ALIAS, new util.TextEncoder().encodeInto(alias));
  return query;
}

async function read(alias: string): Promise<string> {
  const query = queryFor(alias);
  query.set(asset.Tag.RETURN_TYPE, asset.ReturnType.ALL);
  try {
    const entries = await asset.query(query);
    if (!entries.length) {
      return '';
    }
    const value = entries[0].get(asset.Tag.SECRET) as Uint8Array;
    return util.TextDecoder.create('utf-8').decodeToString(value);
  } catch (err) {
    if ((err as BusinessError).code === asset.ErrorCode.NOT_FOUND) {
      return '';
    }
    throw new Error('无法读取系统安全存储');
  }
}

async function write(alias: string, value: string): Promise<void> {
  const fields = queryFor(alias);
  fields.set(asset.Tag.SECRET, new util.TextEncoder().encodeInto(value));
  fields.set(asset.Tag.ACCESSIBILITY, asset.Accessibility.DEVICE_UNLOCKED);
  fields.set(asset.Tag.CONFLICT_RESOLUTION, asset.ConflictResolution.OVERWRITE);
  try {
    await asset.add(fields);
  } catch {
    throw new Error('无法写入系统安全存储');
  }
}

export class UpdateOptions {
  enabled: boolean = false;
  channel: string = '';
  last: number = 0;
  skipped: string = '';
}

export async function readPageSize(): Promise<number> {
  const value = await read('lanfile.pageSize');
  return value ? Number(value) : 50;
}

export async function savePageSize(size: number): Promise<void> {
  await write('lanfile.pageSize', size.toString());
}

export async function updateOptions(): Promise<UpdateOptions> {
  const value = await read('lanfile.updates');
  return value ? JSON.parse(value) as UpdateOptions : new UpdateOptions();
}

export async function saveOptions(value: UpdateOptions): Promise<void> {
  await write('lanfile.updates', JSON.stringify(value));
}

/** 不读取硬件标识；同一次安装对同一台服务器保留客户端身份。 */
export async function clientId(): Promise<string> {
  let id = await read('lanfile.client');
  if (id.length === 0) {
    id = util.generateRandomUUID();
    await write('lanfile.client', id);
  }
  return id;
}

export async function restoreServer(): Promise<Server | undefined> {
  const value = await read('lanfile.server');
  if (!value) {
    return undefined;
  }
  const server = JSON.parse(value) as Server;
  if (!server.base.startsWith('https://') || !server.token || !server.id) {
    throw new Error('配对记录无效');
  }
  return server;
}

export async function rememberServer(server: Server): Promise<void> {
  await write('lanfile.server', JSON.stringify(server));
}

export async function forgetServer(): Promise<void> {
  try {
    await asset.remove(queryFor('lanfile.server'));
  } catch (err) {
    if ((err as BusinessError).code !== asset.ErrorCode.NOT_FOUND) {
      throw new Error('无法移除本机配对');
    }
  }
}
