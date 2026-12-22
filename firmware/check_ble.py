"""Bench smoke test: python -m pip install bleak; python check_ble.py"""
import asyncio
import struct
from bleak import BleakClient, BleakScanner

SERVICE = '7431aa00-4d21-4db4-b100-000000000001'
CHAR = '7431aa00-4d21-4db4-b100-000000000002'


async def main():
    device = await BleakScanner.find_device_by_filter(
        lambda _, adv: SERVICE in adv.service_uuids, timeout=12)
    if not device:
        raise RuntimeError('BasBoost service not found')
    frames = asyncio.Queue()
    async with BleakClient(device) as client:
        await client.start_notify(CHAR, lambda _, data: frames.put_nowait(data))
        for i in range(20):
            data = await asyncio.wait_for(frames.get(), 4)
            bar, duty, mv, target, raw, die, mode, calc, reason, seq, protocol, flags = struct.unpack('<hHHHHhBBBBBB', data)
            assert protocol == 3 and flags in (0, 1)
            assert -100 <= die <= 1250, f'Invalid die temperature: {die}'
            assert mode == duty == 0 and 55 <= target <= 150 and 0 <= calc <= 40, 'Expected idle bench'
            assert 0 <= raw <= 4095 and 0 <= mv <= 3300
            if i in (0, 9, 19):
                print(f'frame {i+1}: GPIO0 {raw}/4095, {mv} mV, die {die/10} C')
        await client.stop_notify(CHAR)


if __name__ == '__main__':
    asyncio.run(main())
