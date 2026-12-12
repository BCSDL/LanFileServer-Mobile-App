export const readTicket: (raw: string) => string;
export const approvedToken: (raw: string, requestId: string, serverId: string) => string;
export const authorizationStatus: (status: number) => number;
