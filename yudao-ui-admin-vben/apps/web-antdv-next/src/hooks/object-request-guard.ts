/** 响应仅属于最后一次请求、同一对象和仍有效的组件生命周期。 */
export function createObjectRequestGuard(identity: () => string) {
  let sequence = 0;
  let disposed = false;
  function capture() {
    const current = sequence;
    const owner = identity();
    return () => !disposed && current === sequence && owner === identity();
  }
  return {
    begin() {
      sequence += 1;
      return capture();
    },
    // 同一页面上允许并行的操作共享生命周期，切换对象或会话时一起失效。
    capture,
    dispose() {
      disposed = true;
      sequence += 1;
    },
  };
}
