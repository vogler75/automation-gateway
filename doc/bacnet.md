# BACnet/IP server in Automation Gateway

`Servers.BacNet` exposes selected gateway data as BACnet objects in both applications. Use a unique device instance on the network. The following fragment expects the [PLC4X driver](plc4x.md) named `line1`.

```yaml
Servers:
  BacNet:
    - Id: building
      DeviceId: 1234
      DeviceName: "Line 1 Gateway"
      Port: 47808
      BindAddress: "0.0.0.0"
      BroadcastAddress: "255.255.255.255"
      AnnounceInterval: 60
      Topics:
        - Topic: "plc/line1/node/holding-register:1:INT"
          ObjectId: 101
```

## Discover the BACnet device

The example uses the default UDP port, bind and broadcast addresses and announcement interval. Choose the local adapter and subnet broadcast for multi-interface hosts. `AnnounceInterval` is in seconds. Zero disables periodic I-Am announcements. Check UDP routing and broadcast reachability, particularly across containers and VLANs.

Use a BACnet browser to send Who-Is, find device 1234 and read Analog Value 101. Change the test register and verify Present Value updates. An initial zero can precede the first sample.

## Object instances and value types

The gateway pre-registers configured topics as Analog Value objects with a starting value of zero. `ObjectId` pins the instance for that entry. Use a unique number and a concrete numeric node when a client needs a predictable mapping.

For a new resolved topic the gateway chooses the object type from its first value. Numbers and numeric strings become Analog Value. Booleans and strings representing true or false become Binary Value. Other strings become Multi-state Value with state 1 and the text in Description. A wildcard subscription can produce many distinct objects. An ID on the filter does not pin each resolved item.

BACnet objects can't show [arrays](topics.md#arrays) and [structures](topics.md#structures). The Present Value of a numeric object is then 0, and the log shows one warning for the topic.

[Events](topics.md#events) of OPC UA nodes become Multi-state Value objects with state 1. Description contains the JSON text of the last event. A BACnet client can miss events that follow quickly.

Automatic allocation hashes the fully qualified topic and probes for a free instance on collision. Changing driver IDs or paths can change the instance. Check mappings after configuration changes.

## BACnet write-back

External writes to Present Value can be forwarded to the originating driver. Limit client access and verify write behavior on simulated equipment before enabling writes to a live source. Check the upstream reading after a write.
