console.log('rej start');
await Promise.resolve();
throw new Error('tla rejected');
