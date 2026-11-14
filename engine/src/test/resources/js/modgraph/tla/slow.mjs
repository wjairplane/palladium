console.log('slow start');
for (let i = 0; i < 5; i++) await 0;
console.log('slow end');
export const slow = 'S';
