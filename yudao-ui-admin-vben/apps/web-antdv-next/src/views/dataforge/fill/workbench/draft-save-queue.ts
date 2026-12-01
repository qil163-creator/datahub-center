import type { DataforgeFillApi } from '#/api/dataforge/fill';

type Batch = DataforgeFillApi.OperationApplyReq['operations'];

/** 每个工作项独占队列。请求确认前原批次保留在队首，重试沿用原操作号。 */
export class DraftSaveQueue {
  private readonly operations: Batch = [];
  private saving?: Promise<void>;

  constructor(
    readonly workItemId: string,
    private readonly write: (queue: DraftSaveQueue, batch: Batch) => Promise<void>,
    private readonly onCount: (count: number) => void,
  ) {}

  enqueue(operation: Batch[number]) {
    this.operations.push(operation);
    this.onCount(this.operations.length);
  }

  flush(): Promise<void> {
    this.saving ??= this.drain().finally(() => {
      this.saving = undefined;
    });
    return this.saving;
  }

  private async drain() {
    while (this.operations.length > 0) {
      const batch = [...this.operations];
      await this.write(this, batch);
      this.operations.splice(0, batch.length);
      this.onCount(this.operations.length);
    }
  }
}
