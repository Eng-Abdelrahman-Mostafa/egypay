// The fawry driver's signature and status_map functions for the vector runner.
import { checkoutString, notificationString, statusOf } from '../../../src/drivers/fawry.js';
import { isObject, type Item } from '../../../src/gateway/index.js';
import { int, money, registerFuncs, str } from '../vectors.js';

registerFuncs('signature.fawry', {
  notification_string: (input) => ({ message: notificationString(input.payload) }),
  checkout_string: (input) => {
    const list = Array.isArray(input.items) ? input.items : [];
    const items: Item[] = list.map((raw) => {
      const item = isObject(raw) ? raw : {};
      return {
        id: str(item, 'id'),
        name: str(item, 'name'),
        description: null,
        unit_price: money(item.unit_price),
        quantity: Number(BigInt.asUintN(32, int(item, 'quantity'))),
      };
    });
    return {
      message: checkoutString(
        str(input, 'merchant_code'),
        str(input, 'reference'),
        str(input, 'profile'),
        str(input, 'return_url'),
        items,
      ),
    };
  },
});

registerFuncs('status_map.fawry', {
  status_of: (input) => ({ status: statusOf(str(input, 'raw')) }),
});
