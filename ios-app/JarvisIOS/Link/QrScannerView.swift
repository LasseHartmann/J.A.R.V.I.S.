import AVFoundation
import SwiftUI

/// Native iOS/iPadOS QR Code Scanner for 1-Scan J.A.R.V.I.S. for Windows pairing.
struct QrScannerSheetView: View {
    let accent: Color
    let onScanned: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ZStack {
            QrCameraPreview(onCode: { code in
                onScanned(code)
                dismiss()
            })
            .ignoresSafeArea()

            VStack {
                HStack {
                    Text("Scan J.A.R.V.I.S. Mesh QR Code")
                        .font(.headline)
                        .foregroundStyle(.white)
                    Spacer()
                    Button("Cancel") { dismiss() }
                        .foregroundStyle(accent)
                        .fontWeight(.semibold)
                }
                .padding()
                .background(Color.black.opacity(0.65))

                Spacer()

                RoundedRectangle(cornerRadius: 22)
                    .stroke(accent, lineWidth: 3)
                    .frame(width: 240, height: 240)
                    .shadow(color: accent.opacity(0.55), radius: 14)

                Spacer()

                Text("Open J.A.R.V.I.S. on any device → Settings → Add Device (QR)")
                    .font(.footnote)
                    .foregroundStyle(.white.opacity(0.85))
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(Color.black.opacity(0.65), in: Capsule())
                    .padding(.bottom, 32)
            }
        }
    }
}

private struct QrCameraPreview: UIViewControllerRepresentable {
    let onCode: (String) -> Void

    func makeUIViewController(context: Context) -> QrScannerController {
        let vc = QrScannerController()
        vc.onCode = onCode
        return vc
    }

    func updateUIViewController(_ uiViewController: QrScannerController, context: Context) {}
}

private final class QrScannerController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onCode: ((String) -> Void)?
    private let session = AVCaptureSession()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var emitted = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else { return }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else { return }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]

        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.addSublayer(layer)
        previewLayer = layer

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.session.startRunning()
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.session.stopRunning()
        }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard !emitted,
              let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              let val = obj.stringValue,
              (val.hasPrefix("jarvis-mesh://") || val.hasPrefix("jarvis-pair://")) else { return }
        emitted = true
        session.stopRunning()
        onCode?(val)
    }
}
