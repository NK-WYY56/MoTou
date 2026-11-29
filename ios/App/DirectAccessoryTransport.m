#import "DirectAccessoryTransport.h"
#import <TargetConditionals.h>
#import <objc/message.h>

@interface DirectAccessoryTransport ()
@property(nonatomic, strong) id client;
@property(nonatomic, copy) NSString *connection;
@property(nonatomic, copy) NSString *endpoint;
@property(nonatomic, strong) NSUUID *generation;
@property(nonatomic, assign) NSUInteger txPacketCount;
@property(nonatomic, assign) NSUInteger rxPacketCount;
@end

@implementation DirectAccessoryTransport
static BOOL Failed(NSError **error, NSString *message) {
    if (error) *error = [NSError errorWithDomain:@"TDSCarKit.DirectTransport" code:1
                                      userInfo:@{NSLocalizedDescriptionKey:message}];
    return NO;
}
static BOOL HasMethod(id object, NSString *name, NSUInteger arguments) {
    SEL selector = NSSelectorFromString(name);
    return [object respondsToSelector:selector] &&
           [object methodSignatureForSelector:selector].numberOfArguments == arguments + 2;
}
static NSString *HexPrefix(NSData *data, NSUInteger limit) {
    if (!data || data.length == 0) return @"";
    NSUInteger n = MIN(data.length, limit);
    const uint8_t *bytes = (const uint8_t *)data.bytes;
    NSMutableString *hex = [NSMutableString stringWithCapacity:n * 2];
    for (NSUInteger i = 0; i < n; i++) [hex appendFormat:@"%02X", bytes[i]];
    if (data.length > limit) [hex appendString:@"..."];
    return hex;
}
+ (NSString *)probeEnvironmentSummary {
#if TARGET_OS_MACCATALYST || TARGET_OS_SIMULATOR
    return @"Simulator/Catalyst (CoreAccessories unavailable)";
#else
    NSBundle *bundle = [NSBundle bundleWithPath:@"/System/Library/PrivateFrameworks/CoreAccessories.framework"];
    BOOL loaded = bundle ? [bundle load] : NO;
    NSString *ver = [bundle objectForInfoDictionaryKey:@"CFBundleShortVersionString"] ?: @"?";
    NSString *build = [bundle objectForInfoDictionaryKey:@"CFBundleVersion"] ?: @"?";
    Class cls = NSClassFromString(@"ACCTransportClient");
    if (!cls || !HasMethod(cls, @"sharedClient", 0)) {
        return [NSString stringWithFormat:@"loaded=%d ver=%@(%@) ACCTransportClient=%@ sharedClient=0",
                loaded ? 1 : 0, ver, build, cls ? @"OK" : @"NIL"];
    }
    id client = ((id (*)(id, SEL))objc_msgSend)(cls, NSSelectorFromString(@"sharedClient"));
    if (!client) {
        return [NSString stringWithFormat:@"loaded=%d ver=%@(%@) sharedClient=NIL", loaded ? 1 : 0, ver, build];
    }
    BOOL sConn = HasMethod(client, @"createConnectionWithType:andIdentifier:", 2);
    BOOL sEP6 = HasMethod(client, @"createEndpointWithTransportType:andProtocol:andIdentifier:andDataOutHandler:forConnectionWithUUID:publishConnection:", 6);
    BOOL sEP5Pub = HasMethod(client, @"createEndpointWithTransportType:andProtocol:andIdentifier:forConnectionWithUUID:publishConnection:", 5);
    BOOL sPub = HasMethod(client, @"publishConnectionWithUUID:", 1);
    BOOL sSetH = HasMethod(client, @"setHandler:forEndpointWithUUID:", 2);
    BOOL sIn = HasMethod(client, @"processIncomingData:forEndpointWithUUID:", 2);
    BOOL sDep = HasMethod(client, @"destroyEndpointWithUUID:", 1);
    BOOL sDcn = HasMethod(client, @"destroyConnectionWithUUID:", 1);
    return [NSString stringWithFormat:@"loaded=%d ver=%@(%@) client=%@ sel[conn=%d ep6=%d ep5pub=%d pub=%d setH=%d in=%d dep=%d dcn=%d]",
            loaded ? 1 : 0, ver, build, NSStringFromClass([client class]),
            sConn, sEP6, sEP5Pub, sPub, sSetH, sIn, sDep, sDcn];
#endif
}
- (void)emitDiag:(NSString *)message {
    if (!message.length) return;
    if ([NSThread isMainThread]) {
        if (self.onDiagnostic) self.onDiagnostic(message);
    } else {
        __weak DirectAccessoryTransport *weakSelf = self;
        dispatch_async(dispatch_get_main_queue(), ^{
            DirectAccessoryTransport *strongSelf = weakSelf;
            if (strongSelf.onDiagnostic) strongSelf.onDiagnostic(message);
        });
    }
}
- (BOOL)startWithIdentifier:(NSString *)identifier transportType:(NSUInteger)transportType error:(NSError **)error {
    [self stop];
    if (transportType != 2 && transportType != 8) return Failed(error, @"不支持的本机传输类型。");
#if TARGET_OS_MACCATALYST || TARGET_OS_SIMULATOR
    return Failed(error, @"This transport test requires a physical iPhone; Catalyst and Simulator are not supported.");
#else
    @try {
        [self emitDiag:[NSString stringWithFormat:@"环境检查: %@", [DirectAccessoryTransport probeEnvironmentSummary]]];
        Class cls = NSClassFromString(@"ACCTransportClient");
        if (!cls) {
            [[NSBundle bundleWithPath:@"/System/Library/PrivateFrameworks/CoreAccessories.framework"] load];
            cls = NSClassFromString(@"ACCTransportClient");
        }
        if (!cls || !HasMethod(cls, @"sharedClient", 0)) {
            [self emitDiag:@"ACCTransportClient 类或 sharedClient 不可用"];
            return Failed(error, @"CoreAccessories ACCTransportClient is unavailable on this iOS build.");
        }
        self.client = ((id (*)(id, SEL))objc_msgSend)(cls, NSSelectorFromString(@"sharedClient"));
        NSString *create = @"createConnectionWithType:andIdentifier:";
        NSString *endpoint = @"createEndpointWithTransportType:andProtocol:andIdentifier:andDataOutHandler:forConnectionWithUUID:publishConnection:";
        NSMutableArray<NSString *> *missing = [NSMutableArray array];
        if (!HasMethod(self.client, create, 2)) [missing addObject:create];
        if (!HasMethod(self.client, endpoint, 6)) [missing addObject:endpoint];
        if (!HasMethod(self.client, @"processIncomingData:forEndpointWithUUID:", 2)) [missing addObject:@"processIncomingData:forEndpointWithUUID:"];
        if (!HasMethod(self.client, @"destroyEndpointWithUUID:", 1)) [missing addObject:@"destroyEndpointWithUUID:"];
        if (!HasMethod(self.client, @"destroyConnectionWithUUID:", 1)) [missing addObject:@"destroyConnectionWithUUID:"];
        if (missing.count > 0) {
            [self emitDiag:[NSString stringWithFormat:@"缺少 CoreAccessories 选择器: %@", [missing componentsJoinedByString:@", "]]];
            [self stop];
            return Failed(error, @"CoreAccessories transport methods are unavailable or have changed.");
        }
        // Try connection type 2, then 1; the Wi-Fi endpoint uses transport type 2.
        NSUInteger usedConnType = 2;
        id connection = ((id (*)(id, SEL, NSUInteger, id))objc_msgSend)(self.client, NSSelectorFromString(create), 2, identifier);
        if (!connection) {
            [self emitDiag:@"createConnectionWithType:2 返回 nil，回退尝试 type:1"];
            usedConnType = 1;
            connection = ((id (*)(id, SEL, NSUInteger, id))objc_msgSend)(self.client, NSSelectorFromString(create), 1, identifier);
        }
        if (![connection isKindOfClass:NSString.class]) {
            [self emitDiag:[NSString stringWithFormat:@"createConnectionWithType:1/2 均失败 (返回=%@)", connection ?: @"nil"]];
            [self stop];
            return Failed(error, @"CoreAccessories refused the connection. This signed app may lack access to the private transport.");
        }
        self.connection = connection;
        self.generation = NSUUID.UUID;
        self.txPacketCount = 0;
        self.rxPacketCount = 0;
        [self emitDiag:[NSString stringWithFormat:@"已创建连接 type=%lu uuid=%@", (unsigned long)usedConnType, connection]];
        NSUUID *generation = self.generation;
        __weak DirectAccessoryTransport *weakSelf = self;
        // Transport callback signature: v32@?0@\"NSString\"8@\"NSString\"16@\"NSData\"24.
        void (^handler)(NSString *, NSString *, NSData *) = ^(NSString *a, NSString *b, NSData *data) {
            if (![data isKindOfClass:NSData.class] || data.length > 65536) return;
            NSData *copy = [data copy];
            dispatch_async(dispatch_get_main_queue(), ^{
                DirectAccessoryTransport *strongSelf = weakSelf;
                if ([strongSelf.generation isEqual:generation]) {
                    strongSelf.txPacketCount += 1;
                    if (strongSelf.txPacketCount <= 8) {
                        [strongSelf emitDiag:[NSString stringWithFormat:@"系统->配件 包#%lu len=%lu hex=%@",
                                              (unsigned long)strongSelf.txPacketCount, (unsigned long)copy.length, HexPrefix(copy, 12)]];
                    }
                    if (strongSelf.onData) strongSelf.onData(copy);
                }
            });
        };
        id result = ((id (*)(id, SEL, NSUInteger, NSUInteger, id, id, id, BOOL))objc_msgSend)(
            self.client, NSSelectorFromString(endpoint), transportType, 4, nil, handler, self.connection, YES);
        if (![result isKindOfClass:NSString.class]) {
            [self emitDiag:[NSString stringWithFormat:@"createEndpointWithTransportType:%lu protocol:4 失败 (返回=%@)",
                            (unsigned long)transportType, result ?: @"nil"]];
            [self stop];
            return Failed(error, @"CoreAccessories refused to publish an iAP2 endpoint.");
        }
        self.endpoint = result;
        [self emitDiag:[NSString stringWithFormat:@"已发布 iAP2 端点 ep=%@ (transport=%lu protocol=4)", result, (unsigned long)transportType]];
        return YES;
    } @catch (NSException *exception) {
        [self emitDiag:[NSString stringWithFormat:@"异常 %@: %@ (userInfo=%@)", exception.name, exception.reason ?: @"-", exception.userInfo ?: @{}]];
        [self stop];
        return Failed(error, [NSString stringWithFormat:@"CoreAccessories exception: %@", exception.name]);
    }
#endif
}
- (BOOL)sendData:(NSData *)data error:(NSError **)error {
    if (!self.endpoint || !self.client) return Failed(error, @"Direct transport is not open.");
    @try {
        self.rxPacketCount += 1;
        if (self.rxPacketCount <= 8) {
            [self emitDiag:[NSString stringWithFormat:@"配件->系统 包#%lu len=%lu hex=%@",
                                  (unsigned long)self.rxPacketCount, (unsigned long)data.length, HexPrefix(data, 12)]];
        }
        ((void (*)(id, SEL, id, id))objc_msgSend)(self.client,
            NSSelectorFromString(@"processIncomingData:forEndpointWithUUID:"), data, self.endpoint);
        return YES;
    } @catch (NSException *exception) {
        [self emitDiag:[NSString stringWithFormat:@"写入异常 %@: %@", exception.name, exception.reason ?: @"-"]];
        return Failed(error, [NSString stringWithFormat:@"CoreAccessories write exception: %@", exception.name]);
    }
}
- (void)stop {
    if (self.endpoint || self.connection) {
        [self emitDiag:[NSString stringWithFormat:@"关闭传输 (共收到系统包 %lu, 发送系统包 %lu)",
                        (unsigned long)self.txPacketCount, (unsigned long)self.rxPacketCount]];
    }
    self.generation = nil;
    @try {
        if (self.endpoint && HasMethod(self.client, @"destroyEndpointWithUUID:", 1))
            ((void (*)(id, SEL, id))objc_msgSend)(self.client, NSSelectorFromString(@"destroyEndpointWithUUID:"), self.endpoint);
    } @catch (NSException *exception) { /* Continue cleaning up the connection. */ }
    @try {
        if (self.connection && HasMethod(self.client, @"destroyConnectionWithUUID:", 1))
            ((void (*)(id, SEL, id))objc_msgSend)(self.client, NSSelectorFromString(@"destroyConnectionWithUUID:"), self.connection);
    } @catch (NSException *exception) { /* State is cleared even when the OS refuses cleanup. */ }
    self.endpoint = nil; self.connection = nil; self.client = nil;
}
- (void)dealloc { [self stop]; }
@end
