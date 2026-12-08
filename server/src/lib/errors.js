export class HttpError extends Error {
  constructor(status, code, message) {
    super(message ?? code);
    this.status = status;
    this.code = code;
  }
}

export const badRequest = (code, msg) => new HttpError(400, code, msg);
export const unauthorized = (msg) => new HttpError(401, 'unauthorized', msg);
export const notFound = (code) => new HttpError(404, code, code);
export const tooLarge = (code) => new HttpError(413, code, code);
export const tooMany = () => new HttpError(429, 'rate_limited', 'rate limited');
