'use strict';

// Shared by THS pages and the standalone credential form. No session or DOM access here.
const ThsTransport = {
  temporary(status) {
    return status===408 || status===425 || status===429 || status>=500 && status<600;
  },
  interrupted(error) {
    return ['TypeError','TimeoutError','AbortError'].includes(error?.name);
  }
};
