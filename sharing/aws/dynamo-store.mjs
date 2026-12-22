const conditional = error => error?.name === 'ConditionalCheckFailedException' ||
  (error?.name === 'TransactionCanceledException' && error.CancellationReasons?.every(reason => ['None', 'ConditionalCheckFailed'].includes(reason.Code)));
const number = value => Number(value?.N);
const string = value => value?.S;
const attr = value => ({ S: String(value) });
const num = value => ({ N: String(value) });

export function createDynamoD1({ client, commands, table, clock = Date.now }) {
  const send = (name, input) => client.send(new commands[name](name === 'TransactWriteItemsCommand' ? input : { TableName: table, ...input }));
  const get = async key => (await send('GetItemCommand', { Key: { pk: attr(key) }, ConsistentRead: true })).Item;
  const locate = async id => {
    const route = await get(`route#${id}`);
    if (!route) return null;
    const slot = await get(string(route.slot));
    return slot && string(slot.id) === id ? slot : null;
  };
  const ttl = expires => num(Math.ceil(expires / 1000));

  async function rate(bucket, expires, cap) {
    const slot = `rate#${(Number.parseInt(bucket.slice(0, 8), 16) % 2048).toString().padStart(4, '0')}`;
    for (let attempt = 0; attempt < 8; attempt++) {
      const previous = await get(slot);
      const active = previous && number(previous.expires_at) > clock();
      if (active && (string(previous.bucket) !== bucket || number(previous.count) >= cap)) return null;
      const count = active ? number(previous.count) + 1 : 1;
      const version = previous ? number(previous.version) + 1 : 1;
      try {
        await send('PutItemCommand', { Item: { pk: attr(slot), bucket: attr(bucket), count: num(count),
          version: num(version), expires_at: num(expires), ttl: ttl(expires) },
        ConditionExpression: previous ? '#version = :version' : 'attribute_not_exists(pk)',
        ...(previous ? { ExpressionAttributeNames: { '#version': 'version' }, ExpressionAttributeValues: { ':version': previous.version } } : {}) });
        return { count };
      } catch (error) { if (!conditional(error)) throw error; }
    }
    return null;
  }

  async function createRoom(id, expires, state, capacity) {
    const start = [...id].reduce((sum, character) => sum + character.charCodeAt(0), 0) % capacity;
    for (let offset = 0; offset < capacity; offset++) {
      const slot = `room#${String((start + offset) % capacity).padStart(2, '0')}`;
      try {
        await send('TransactWriteItemsCommand', { TransactItems: [
          { Put: { TableName: table, Item: { pk: attr(slot), id: attr(id), version: num(0), expires_at: num(expires), state: attr(state), ttl: ttl(expires) },
            ConditionExpression: 'attribute_not_exists(pk) OR expires_at <= :now', ExpressionAttributeValues: { ':now': num(clock()) } } },
          { Put: { TableName: table, Item: { pk: attr(`route#${id}`), slot: attr(slot), expires_at: num(expires), ttl: ttl(expires) },
            ConditionExpression: 'attribute_not_exists(pk)' } }
        ] });
        return 1;
      } catch (error) { if (!conditional(error)) throw error; }
    }
    return 0;
  }

  async function updateRoom(state, id, version) {
    const slot = await locate(id);
    if (!slot) return 0;
    try {
      await send('UpdateItemCommand', { Key: { pk: slot.pk }, UpdateExpression: 'SET #state = :state, #version = :next',
        ConditionExpression: 'id = :id AND #version = :version AND expires_at > :now',
        ExpressionAttributeNames: { '#state': 'state', '#version': 'version' },
        ExpressionAttributeValues: { ':state': attr(state), ':next': num(version + 1), ':id': attr(id), ':version': num(version), ':now': num(clock()) } });
      return 1;
    } catch (error) { if (conditional(error)) return 0; throw error; }
  }

  async function closeRoom(state, expires, id, version) {
    const slot = await locate(id);
    if (!slot) return 0;
    try {
      await send('TransactWriteItemsCommand', { TransactItems: [
        { Update: { TableName: table, Key: { pk: slot.pk },
          UpdateExpression: 'SET #state = :state, #version = :next, expires_at = :expires, #ttl = :ttl',
          ConditionExpression: 'id = :id AND #version = :version AND expires_at > :now',
          ExpressionAttributeNames: { '#state': 'state', '#version': 'version', '#ttl': 'ttl' },
          ExpressionAttributeValues: { ':state': attr(state), ':next': num(version + 1), ':expires': num(expires), ':ttl': ttl(expires),
            ':id': attr(id), ':version': num(version), ':now': num(clock()) } } },
        { Update: { TableName: table, Key: { pk: attr(`route#${id}`) },
          UpdateExpression: 'SET expires_at = :expires, #ttl = :ttl',
          ConditionExpression: 'slot = :slot AND expires_at > :now',
          ExpressionAttributeNames: { '#ttl': 'ttl' },
          ExpressionAttributeValues: { ':expires': num(expires), ':ttl': ttl(expires), ':slot': slot.pk, ':now': num(clock()) } } }
      ] });
      return 1;
    } catch (error) { if (conditional(error)) return 0; throw error; }
  }

  async function deleteRoom(id, version) {
    const slot = await locate(id);
    if (!slot) return 0;
    try {
      await send('TransactWriteItemsCommand', { TransactItems: [
        { Delete: { TableName: table, Key: { pk: slot.pk }, ConditionExpression: 'id = :id AND #version = :version',
          ExpressionAttributeNames: { '#version': 'version' }, ExpressionAttributeValues: { ':id': attr(id), ':version': num(version) } } },
        { Delete: { TableName: table, Key: { pk: attr(`route#${id}`) }, ConditionExpression: 'slot = :slot',
          ExpressionAttributeValues: { ':slot': slot.pk } } }
      ] });
      return 1;
    } catch (error) { if (conditional(error)) return 0; throw error; }
  }

  async function createPair(slot, id, expires, state, now) {
    try {
      await send('PutItemCommand', { Item: { pk: attr(`pair#${slot}`), id: attr(id), version: num(0),
        expires_at: num(expires), state: attr(state), ttl: ttl(expires) },
      ConditionExpression: 'attribute_not_exists(pk) OR expires_at <= :now',
      ExpressionAttributeValues: { ':now': num(now) } });
      return 1;
    } catch (error) { if (conditional(error)) return 0; throw error; }
  }

  async function updatePair(state, expires, slot, id, version, now) {
    try {
      await send('UpdateItemCommand', { Key: { pk: attr(`pair#${slot}`) },
        UpdateExpression: 'SET #state = :state, #version = :next' +
          (expires === null ? ' REMOVE expires_at, #ttl' : ', expires_at = :expires, #ttl = :ttl'),
        ConditionExpression: 'id = :id AND #version = :version AND (attribute_not_exists(expires_at) OR expires_at > :now)',
        ExpressionAttributeNames: { '#state': 'state', '#version': 'version', '#ttl': 'ttl' },
        ExpressionAttributeValues: { ':state': attr(state), ':next': num(version + 1), ':id': attr(id),
          ':version': num(version), ':now': num(now),
          ...(expires === null ? {} : { ':expires': num(expires), ':ttl': ttl(expires) }) } });
      return 1;
    } catch (error) { if (conditional(error)) return 0; throw error; }
  }

  async function deletePair(slot, id, version) {
    try {
      await send('DeleteItemCommand', { Key: { pk: attr(`pair#${slot}`) },
        ConditionExpression: 'id = :id AND #version = :version',
        ExpressionAttributeNames: { '#version': 'version' },
        ExpressionAttributeValues: { ':id': attr(id), ':version': num(version) } });
      return 1;
    } catch (error) { if (conditional(error)) return 0; throw error; }
  }

  async function cleanup(prefixes, now) {
    let next;
    do {
      const result = await send('ScanCommand', { ProjectionExpression: 'pk, expires_at',
        FilterExpression: 'expires_at <= :now', ExpressionAttributeValues: { ':now': num(now) },
        ...(next ? { ExclusiveStartKey: next } : {}) });
      for (const item of result.Items || []) {
        if (!prefixes.some(prefix => string(item.pk).startsWith(prefix))) continue;
        try {
          await send('DeleteItemCommand', { Key: { pk: item.pk }, ConditionExpression: 'expires_at <= :now',
            ExpressionAttributeValues: { ':now': num(now) } });
        } catch (error) { if (!conditional(error)) throw error; }
      }
      next = result.LastEvaluatedKey;
    } while (next);
    return 0;
  }

  const operation = (sql, values) => {
    const query = sql.replace(/\s+/g, ' ').trim();
    return {
      async first() {
        if (query.startsWith('SELECT completed_at FROM rendezvous_maintenance')) {
          const item = await get('maintenance#cleanup');
          return item ? { completed_at: number(item.completed_at) } : null;
        }
        if (query.startsWith('INSERT INTO rendezvous_rates')) return rate(values[0], values[1], values[3]);
        if (query.startsWith('SELECT id, public_key FROM rendezvous_enrollments')) {
          const item = await get(`enrollment#${values[0]}`);
          return item ? { id: string(item.id), public_key: string(item.public_key) } : null;
        }
        if (query.startsWith('SELECT version, expires_at, state FROM rendezvous_pairs')) {
          const item = await get(`pair#${values[0]}`);
          if (!item || string(item.id) !== values[1]) return null;
          return { version: number(item.version), expires_at: item.expires_at ? number(item.expires_at) : null, state: string(item.state) };
        }
        if (query.startsWith('SELECT version, expires_at, state FROM rendezvous_rooms')) {
          const item = await locate(values[0]);
          return item ? { version: number(item.version), expires_at: number(item.expires_at), state: string(item.state) } : null;
        }
        throw new Error('Unsupported database query');
      },
      async run() {
        let changes;
        if (query.startsWith('INSERT INTO rendezvous_rooms')) changes = await createRoom(...values);
        else if (query.startsWith('UPDATE rendezvous_rooms SET state = ?, expires_at = ?')) changes = await closeRoom(...values);
        else if (query.startsWith('UPDATE rendezvous_rooms')) changes = await updateRoom(...values);
        else if (query.startsWith('DELETE FROM rendezvous_rooms WHERE id =')) changes = await deleteRoom(...values);
        else if (query.startsWith('INSERT INTO rendezvous_pairs')) changes = await createPair(...values);
        else if (query.startsWith('UPDATE rendezvous_pairs')) changes = await updatePair(...values);
        else if (query.startsWith('DELETE FROM rendezvous_pairs WHERE slot =')) changes = await deletePair(...values);
        else if (query.startsWith('DELETE FROM rendezvous_pairs WHERE expires_at')) changes = await cleanup(['pair#'], values[0]);
        else if (query.startsWith('DELETE FROM rendezvous_rooms WHERE expires_at')) changes = await cleanup(['room#', 'route#'], values[0]);
        else if (query.startsWith('DELETE FROM rendezvous_rates WHERE expires_at')) changes = await cleanup(['rate#'], values[0]);
        else if (query.startsWith('INSERT INTO rendezvous_maintenance')) {
          await send('PutItemCommand', { Item: { pk: attr('maintenance#cleanup'), completed_at: num(values[0]) } });
          changes = 1;
        } else throw new Error('Unsupported database update');
        return { meta: { changes } };
      }
    };
  };
  return { prepare: sql => ({ ...operation(sql, []), bind: (...values) => operation(sql, values) }) };
}
