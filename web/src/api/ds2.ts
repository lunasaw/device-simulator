import { DS2_OPERATIONS, type DS2OperationId } from './catalog';
import { ds2Client, type DS2InvokeOptions } from './client';

export type DS2OperationApi = {
  [K in DS2OperationId]: <T = any>(options?: DS2InvokeOptions) => Promise<T>;
};

const apiMap = {} as Record<DS2OperationId, <T = any>(options?: DS2InvokeOptions) => Promise<T>>;

for (const opId of Object.keys(DS2_OPERATIONS) as DS2OperationId[]) {
  apiMap[opId] = <T = any>(options?: DS2InvokeOptions) => ds2Client.invoke<T>(opId, options);
}

/**
 * Full 138-operation strongly indexed DS2 client facade.
 * Every operationId from docs/contracts/product-v1/openapi.json is directly callable.
 */
export const ds2Api: DS2OperationApi = apiMap as DS2OperationApi;

export { ds2Client, DS2_OPERATIONS };
export type { DS2OperationId, DS2InvokeOptions };
