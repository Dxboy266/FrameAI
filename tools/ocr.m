#import <Foundation/Foundation.h>
#import <AppKit/AppKit.h>
#import <Vision/Vision.h>

int main(int argc, char **argv) {
    @autoreleasepool {
        if (argc < 2) return 1;
        NSImage *img = [[NSImage alloc] initWithContentsOfFile:[NSString stringWithUTF8String:argv[1]]];
        if (!img) { printf("cannot load\n"); return 1; }
        CGImageRef cg = [img CGImageForProposedRect:NULL context:NULL hints:NULL];
        VNRecognizeTextRequest *req = [[VNRecognizeTextRequest alloc] init];
        req.recognitionLanguages = @[@"zh-Hans", @"en-US"];
        req.recognitionLevel = VNRequestTextRecognitionLevelAccurate;
        req.usesLanguageCorrection = NO;
        VNImageRequestHandler *handler = [[VNImageRequestHandler alloc] initWithCGImage:cg options:@{}];
        NSError *err = nil;
        [handler performRequests:@[req] error:&err];
        CGFloat W = CGImageGetWidth(cg), H = CGImageGetHeight(cg);
        for (VNRecognizedTextObservation *obs in req.results) {
            VNRecognizedText *c = [obs topCandidates:1].firstObject;
            if (!c) continue;
            CGRect b = obs.boundingBox;
            printf("%s  @(%d,%d,%d,%d)\n", c.string.UTF8String,
                   (int)(b.origin.x * W), (int)((1 - b.origin.y - b.size.height) * H),
                   (int)(b.size.width * W), (int)(b.size.height * H));
        }
    }
    return 0;
}
