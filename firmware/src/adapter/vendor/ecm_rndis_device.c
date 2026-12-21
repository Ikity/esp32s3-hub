/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2020 Peter Lawrence
 * Copyright (c) 2019 Ha Thach (tinyusb.org)
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 *
 * This file is part of the TinyUSB stack.
 */

#include "tusb_option.h"

#if ( CFG_TUD_ENABLED && CFG_TUD_ECM_RNDIS )

#include "device/usbd.h"
#include "device/usbd_pvt.h"

#include "class/net/net_device.h"
#include "rndis_protocol.h"

void rndis_class_set_handler(uint8_t *data, int size); /* found in ./misc/networking/rndis_reports.c */

//--------------------------------------------------------------------+
// MACRO CONSTANT TYPEDEF
//--------------------------------------------------------------------+
typedef struct
{
  uint8_t itf_num;      // Index number of Management Interface, +1 for Data Interface
  uint8_t itf_data_alt; // Alternate setting of Data Interface. 0 : inactive, 1 : active

  uint8_t ep_notif;
  uint8_t ep_in;
  uint8_t ep_out;

  bool ecm_mode;

  // Endpoint descriptor use to open/close when receiving SetInterface
  // TODO since configuration descriptor may not be long-lived memory, we should
  // keep a copy of endpoint attribute instead
  uint8_t const * ecm_desc_epdata;

} netd_interface_t;

#define CFG_TUD_NET_PACKET_PREFIX_LEN sizeof(rndis_data_packet_t)
#define CFG_TUD_NET_PACKET_SUFFIX_LEN 0

CFG_TUD_MEM_SECTION CFG_TUSB_MEM_ALIGN tu_static
uint8_t received[1600]; // 25 full-speed packets, including RNDIS prefix

CFG_TUD_MEM_SECTION CFG_TUSB_MEM_ALIGN tu_static
uint8_t transmitted[CFG_TUD_NET_PACKET_PREFIX_LEN + CFG_TUD_NET_MTU + CFG_TUD_NET_PACKET_PREFIX_LEN];

struct ecm_notify_struct
{
  tusb_control_request_t header;
  uint32_t downlink, uplink;
};

tu_static const struct ecm_notify_struct ecm_notify_nc =
{
  .header = {
    .bmRequestType = 0xA1,
    .bRequest = 0 /* NETWORK_CONNECTION aka NetworkConnection */,
    .wValue = 1 /* Connected */,
    .wLength = 0,
  },
};

tu_static const struct ecm_notify_struct ecm_notify_csc =
{
  .header = {
    .bmRequestType = 0xA1,
    .bRequest = 0x2A /* CONNECTION_SPEED_CHANGE aka ConnectionSpeedChange */,
    .wLength = 8,
  },
  .downlink = 9728000,
  .uplink = 9728000,
};

// TODO remove CFG_TUD_MEM_SECTION, control internal buffer is already in this special section
CFG_TUD_MEM_SECTION CFG_TUSB_MEM_ALIGN tu_static union
{
  uint8_t rndis_buf[512];
  struct ecm_notify_struct ecm_buf;
} notify;

//--------------------------------------------------------------------+
// INTERNAL OBJECT & FUNCTION DECLARATION
//--------------------------------------------------------------------+
// TODO remove CFG_TUD_MEM_SECTION
CFG_TUD_MEM_SECTION tu_static netd_interface_t _netd_itf;

tu_static bool can_xmit;
static bool retry_out, retry_in;
static uint16_t retry_len;
static uint16_t tx_offset,tx_total;
static uint32_t submitted_at;
static bool waiting_clear;
extern uint32_t adapter_millis(void);
extern void adapter_pipe_timeout(uint16_t offset,uint16_t total);
static uint8_t *pending_report;
static uint16_t report_len;
extern bool adapter_link_up(void);
static bool initialized, reply_pending, media_pending, last_link;
CFG_TUD_MEM_SECTION CFG_TUSB_MEM_ALIGN static uint8_t media_note[8] = {1};
CFG_TUD_MEM_SECTION CFG_TUSB_MEM_ALIGN static rndis_indicate_status_t media;

// Only the USB task updates this state. A command completion takes priority
// over a link indication, even when Windows sends KEEPALIVE before GET.
static void check_media(void)
{
  if (!initialized || reply_pending || media_pending || last_link == adapter_link_up()) return;
  media_pending = true;
  netd_report(media_note, sizeof(media_note));
}
extern void adapter_usb_error(void);
extern void adapter_tx_done(bool success);
extern void adapter_tx_poll(void *);
extern void adapter_rx_blocked(bool);

void tud_network_recv_renew(void)
{
  retry_out = !usbd_edpt_xfer(0, _netd_itf.ep_out, received, sizeof(received));
  adapter_rx_blocked(retry_out);
  if (retry_out) adapter_usb_error();
}

static void do_in_xfer(void)
{
  // Keep the entire submission within one full-speed FIFO packet. A full
  // packet continues the same host bulk read; only the last one is short.
  uint16_t len = tx_total - tx_offset;
  if (len > CFG_TUD_NET_ENDPOINT_SIZE) len = CFG_TUD_NET_ENDPOINT_SIZE;
  can_xmit = false;
  retry_len = len;
  submitted_at = adapter_millis();
  retry_in = !usbd_edpt_xfer(0, _netd_itf.ep_in, len ? transmitted + tx_offset : NULL, len);
  if (retry_in) adapter_usb_error();
}

// Only called from the TinyUSB task. Retry rejected submissions, never
// resubmit data after a transfer with an unknown completion status.
void netd_service(void)
{
  if (!_netd_itf.ep_out || !_netd_itf.ep_in) return;
  if (usbd_edpt_ready(0, _netd_itf.ep_out)) tud_network_recv_renew();
  if (waiting_clear) {
    // Let the host issue CLEAR_FEATURE so both ends reset the data toggle.
    if (usbd_edpt_ready(0, _netd_itf.ep_in)) {
      waiting_clear = false;
      can_xmit = true;
    }
  } else if (retry_in) {
    if (usbd_edpt_ready(0, _netd_itf.ep_in)) do_in_xfer();
  } else if (!can_xmit && tx_total && (uint32_t)(adapter_millis()-submitted_at)>=5000) {
    // The controller accepted this packet but no callback arrived. Abort
    // only bulk IN. Never append a partial frame to a later host read.
    waiting_clear = true;
    adapter_pipe_timeout(tx_offset,tx_total);
    usbd_edpt_stall(0, _netd_itf.ep_in);
    tx_total = 0;
    adapter_tx_done(false);
  }
  if (pending_report && usbd_edpt_ready(0, _netd_itf.ep_notif))
    netd_report(pending_report, report_len);
  check_media();
  if (can_xmit) adapter_tx_poll(NULL);
}

void netd_report(uint8_t *buf, uint16_t len)
{
  uint8_t const rhport = 0;

  // RNDIS uses a static RESPONSE_AVAILABLE notification, including for
  // Windows keepalive replies. Do not lose one while the endpoint is busy.
  if (!_netd_itf.ecm_mode) {
    pending_report = buf;
    report_len = len;
  }
  if (!usbd_edpt_ready(rhport, _netd_itf.ep_notif)) return;
  if (usbd_edpt_xfer(rhport, _netd_itf.ep_notif, buf, len)) pending_report = NULL;
  else adapter_usb_error();
}

//--------------------------------------------------------------------+
// USBD Driver API
//--------------------------------------------------------------------+
void netd_init(void)
{
  can_xmit = false;
  retry_in = retry_out = false;
  waiting_clear = false;
  tx_offset = tx_total = 0;
  pending_report = NULL;
  initialized = reply_pending = media_pending = last_link = false;
  adapter_rx_blocked(false);
  tu_memclr(&_netd_itf, sizeof(_netd_itf));
}

void netd_reset(uint8_t rhport)
{
  (void) rhport;

  netd_init();
}

uint16_t netd_open(uint8_t rhport, tusb_desc_interface_t const * itf_desc, uint16_t max_len)
{
  bool const is_rndis = (TUD_RNDIS_ITF_CLASS    == itf_desc->bInterfaceClass    &&
                         TUD_RNDIS_ITF_SUBCLASS == itf_desc->bInterfaceSubClass &&
                         TUD_RNDIS_ITF_PROTOCOL == itf_desc->bInterfaceProtocol);

  bool const is_ecm = (TUSB_CLASS_CDC                           == itf_desc->bInterfaceClass &&
                       CDC_COMM_SUBCLASS_ETHERNET_CONTROL_MODEL == itf_desc->bInterfaceSubClass &&
                       0x00                                     == itf_desc->bInterfaceProtocol);

  TU_VERIFY(is_rndis || is_ecm, 0);

  // confirm interface hasn't already been allocated
  TU_ASSERT(0 == _netd_itf.ep_notif, 0);

  // sanity check the descriptor
  _netd_itf.ecm_mode = is_ecm;

  //------------- Management Interface -------------//
  _netd_itf.itf_num = itf_desc->bInterfaceNumber;

  uint16_t drv_len = sizeof(tusb_desc_interface_t);
  uint8_t const * p_desc = tu_desc_next( itf_desc );

  // Communication Functional Descriptors
  while ( TUSB_DESC_CS_INTERFACE == tu_desc_type(p_desc) && drv_len <= max_len )
  {
    drv_len += tu_desc_len(p_desc);
    p_desc   = tu_desc_next(p_desc);
  }

  // notification endpoint (if any)
  if ( TUSB_DESC_ENDPOINT == tu_desc_type(p_desc) )
  {
    TU_ASSERT( usbd_edpt_open(rhport, (tusb_desc_endpoint_t const *) p_desc), 0 );

    _netd_itf.ep_notif = ((tusb_desc_endpoint_t const *) p_desc)->bEndpointAddress;

    drv_len += tu_desc_len(p_desc);
    p_desc   = tu_desc_next(p_desc);
  }

  //------------- Data Interface -------------//
  // - RNDIS Data followed immediately by a pair of endpoints
  // - CDC-ECM data interface has 2 alternate settings
  //   - 0 : zero endpoints for inactive (default)
  //   - 1 : IN & OUT endpoints for active networking
  TU_ASSERT(TUSB_DESC_INTERFACE == tu_desc_type(p_desc), 0);

  do
  {
    tusb_desc_interface_t const * data_itf_desc = (tusb_desc_interface_t const *) p_desc;
    TU_ASSERT(TUSB_CLASS_CDC_DATA == data_itf_desc->bInterfaceClass, 0);

    drv_len += tu_desc_len(p_desc);
    p_desc   = tu_desc_next(p_desc);
  }while( _netd_itf.ecm_mode && (TUSB_DESC_INTERFACE == tu_desc_type(p_desc)) && (drv_len <= max_len) );

  // Pair of endpoints
  TU_ASSERT(TUSB_DESC_ENDPOINT == tu_desc_type(p_desc), 0);

  if ( _netd_itf.ecm_mode )
  {
    // ECM by default is in-active, save the endpoint attribute
    // to open later when received setInterface
    _netd_itf.ecm_desc_epdata = p_desc;
  }else
  {
    // Open endpoint pair for RNDIS
    TU_ASSERT( usbd_open_edpt_pair(rhport, p_desc, 2, TUSB_XFER_BULK, &_netd_itf.ep_out, &_netd_itf.ep_in), 0 );

    tud_network_init_cb();

    // we are ready to transmit a packet
    can_xmit = true;

    // prepare for incoming packets
    tud_network_recv_renew();
  }

  drv_len += 2*sizeof(tusb_desc_endpoint_t);

  return drv_len;
}

static void ecm_report(bool nc)
{
  notify.ecm_buf = (nc) ? ecm_notify_nc : ecm_notify_csc;
  notify.ecm_buf.header.wIndex = _netd_itf.itf_num;
  netd_report((uint8_t *)&notify.ecm_buf, (nc) ? sizeof(notify.ecm_buf.header) : sizeof(notify.ecm_buf));
}

// Invoked when a control transfer occurred on an interface of this class
// Driver response accordingly to the request and the transfer stage (setup/data/ack)
// return false to stall control endpoint (e.g unsupported request)
bool netd_control_xfer_cb (uint8_t rhport, uint8_t stage, tusb_control_request_t const * request)
{
  if ( stage == CONTROL_STAGE_SETUP )
  {
    switch ( request->bmRequestType_bit.type )
    {
      case TUSB_REQ_TYPE_STANDARD:
        switch ( request->bRequest )
        {
          case TUSB_REQ_GET_INTERFACE:
          {
            uint8_t const req_itfnum = (uint8_t) request->wIndex;
            TU_VERIFY(_netd_itf.itf_num+1 == req_itfnum);

            tud_control_xfer(rhport, request, &_netd_itf.itf_data_alt, 1);
          }
          break;

          case TUSB_REQ_SET_INTERFACE:
          {
            uint8_t const req_itfnum = (uint8_t) request->wIndex;
            uint8_t const req_alt    = (uint8_t) request->wValue;

            // Only valid for Data Interface with Alternate is either 0 or 1
            TU_VERIFY(_netd_itf.itf_num+1 == req_itfnum && req_alt < 2);

            // ACM-ECM only: qequest to enable/disable network activities
            TU_VERIFY(_netd_itf.ecm_mode);

            _netd_itf.itf_data_alt = req_alt;

            if ( _netd_itf.itf_data_alt )
            {
              // TODO since we don't actually close endpoint
              // hack here to not re-open it
              if ( _netd_itf.ep_in == 0 && _netd_itf.ep_out == 0 )
              {
                TU_ASSERT(_netd_itf.ecm_desc_epdata);
                TU_ASSERT( usbd_open_edpt_pair(rhport, _netd_itf.ecm_desc_epdata, 2, TUSB_XFER_BULK, &_netd_itf.ep_out, &_netd_itf.ep_in) );

                // TODO should be merge with RNDIS's after endpoint opened
                // Also should have opposite callback for application to disable network !!
                tud_network_init_cb();
                can_xmit = true; // we are ready to transmit a packet
                tud_network_recv_renew(); // prepare for incoming packets
              }
            }else
            {
              // TODO close the endpoint pair
              // For now pretend that we did, this should have no harm since host won't try to
              // communicate with the endpoints again
              // _netd_itf.ep_in = _netd_itf.ep_out = 0
            }

            tud_control_status(rhport, request);
          }
          break;

          // unsupported request
          default: return false;
        }
      break;

      case TUSB_REQ_TYPE_CLASS:
        TU_VERIFY (_netd_itf.itf_num == request->wIndex);

        if (_netd_itf.ecm_mode)
        {
          /* the only required CDC-ECM Management Element Request is SetEthernetPacketFilter */
          if (0x43 /* SET_ETHERNET_PACKET_FILTER */ == request->bRequest)
          {
            tud_control_xfer(rhport, request, NULL, 0);
            ecm_report(true);
          }
        }
        else
        {
          if (request->bmRequestType_bit.direction == TUSB_DIR_IN)
          {
            pending_report = NULL;
            if (!reply_pending)
            {
              static uint8_t empty;
              if (!media_pending) return tud_control_xfer(rhport, request, &empty, 1);
              media_pending = false;
              last_link = adapter_link_up();
              media.MessageType = REMOTE_NDIS_INDICATE_STATUS_MSG;
              media.MessageLength = sizeof(media);
              media.Status = last_link ? RNDIS_STATUS_MEDIA_CONNECT : RNDIS_STATUS_MEDIA_DISCONNECT;
              return tud_control_xfer(rhport, request, &media, sizeof(media));
            }
            rndis_generic_msg_t *rndis_msg = (rndis_generic_msg_t *) ((void*) notify.rndis_buf);
            uint32_t msglen = tu_le32toh(rndis_msg->MessageLength);
            TU_ASSERT(msglen <= sizeof(notify.rndis_buf));
            reply_pending = false;
            if (media_pending) netd_report(media_note, sizeof(media_note));
            tud_control_xfer(rhport, request, notify.rndis_buf, (uint16_t) msglen);
          }
          else
          {
            TU_VERIFY(request->wLength <= sizeof(notify.rndis_buf));
            memset(notify.rndis_buf,0,sizeof(notify.rndis_buf));
            tud_control_xfer(rhport, request, notify.rndis_buf, (uint16_t) sizeof(notify.rndis_buf));
          }
        }
      break;

      // unsupported request
      default: return false;
    }
  }
  else if ( stage == CONTROL_STAGE_DATA )
  {
    // Handle RNDIS class control OUT only
    if (request->bmRequestType_bit.type == TUSB_REQ_TYPE_CLASS &&
        request->bmRequestType_bit.direction == TUSB_DIR_OUT   &&
        _netd_itf.itf_num == request->wIndex)
    {
      if ( !_netd_itf.ecm_mode )
      {
        rndis_generic_msg_t *msg = (rndis_generic_msg_t *)(void*)notify.rndis_buf;
        if (msg->MessageType == REMOTE_NDIS_INITIALIZE_MSG || msg->MessageType == REMOTE_NDIS_HALT_MSG)
        {
          initialized = msg->MessageType == REMOTE_NDIS_INITIALIZE_MSG;
          media_pending = false;
          last_link = adapter_link_up();
        }
        rndis_class_set_handler(notify.rndis_buf, request->wLength);
        reply_pending = (msg->MessageType & 0x80000000u) != 0;
      }
    }
  }

  return true;
}

static void handle_incoming_packet(uint32_t len)
{
  uint8_t *pnt = received;
  uint32_t size = 0;

  if (_netd_itf.ecm_mode)
  {
    size = len;
  }
  else
  {
    rndis_data_packet_t *r = (rndis_data_packet_t *) ((void*) pnt);
    if (len >= sizeof(rndis_data_packet_t))
      if ( (r->MessageType == REMOTE_NDIS_PACKET_MSG) && (r->MessageLength <= len))
        if (r->DataOffset <= len - offsetof(rndis_data_packet_t, DataOffset) &&
            r->DataLength <= len - offsetof(rndis_data_packet_t, DataOffset) - r->DataOffset)
        {
          pnt = &received[r->DataOffset + offsetof(rndis_data_packet_t, DataOffset)];
          size = r->DataLength;
        }
  }

  if (!tud_network_recv_cb(pnt, (uint16_t) size))
  {
    /* if a buffer was never handled by user code, we must renew on the user's behalf */
    tud_network_recv_renew();
  }
}

bool netd_xfer_cb(uint8_t rhport, uint8_t ep_addr, xfer_result_t result, uint32_t xferred_bytes)
{
  (void) rhport;
  if (result != XFER_RESULT_SUCCESS) adapter_usb_error();

  /* new packet received */
  if ( ep_addr == _netd_itf.ep_out )
  {
    if (result == XFER_RESULT_SUCCESS) handle_incoming_packet(xferred_bytes);
    else tud_network_recv_renew();
  }

  /* data transmission finished */
  if ( ep_addr == _netd_itf.ep_in )
  {
    if (waiting_clear || !tx_total) return true;
    bool ok = result == XFER_RESULT_SUCCESS && xferred_bytes == retry_len;
    if (ok) {
      tx_offset += retry_len;
      if (tx_offset < tx_total || retry_len == CFG_TUD_NET_ENDPOINT_SIZE) {
        do_in_xfer();
        return true;
      }
    }
    tx_total = 0;
    can_xmit = true;
    adapter_tx_done(ok);
    adapter_tx_poll(NULL);
  }

  if ( _netd_itf.ecm_mode && (ep_addr == _netd_itf.ep_notif) )
  {
    if (sizeof(notify.ecm_buf.header) == xferred_bytes) ecm_report(false);
  }
  if (pending_report && ep_addr == _netd_itf.ep_notif)
    netd_report(pending_report, report_len);

  return true;
}

bool tud_network_can_xmit(uint16_t size)
{
  (void)size;

  return can_xmit;
}

void tud_network_xmit(void *ref, uint16_t arg)
{
  uint8_t *data;
  uint16_t len;

  if (!can_xmit)
    return;

  len = (_netd_itf.ecm_mode) ? 0 : CFG_TUD_NET_PACKET_PREFIX_LEN;
  data = transmitted + len;

  len += tud_network_xmit_cb(data, ref, arg);

  if (!_netd_itf.ecm_mode)
  {
    rndis_data_packet_t *hdr = (rndis_data_packet_t *) ((void*) transmitted);
    memset(hdr, 0, sizeof(rndis_data_packet_t));
    hdr->MessageType = REMOTE_NDIS_PACKET_MSG;
    hdr->MessageLength = len;
    hdr->DataOffset = sizeof(rndis_data_packet_t) - offsetof(rndis_data_packet_t, DataOffset);
    hdr->DataLength = len - sizeof(rndis_data_packet_t);
    // RNDIS short-packet termination: one zero byte outside MessageLength.
    if (len % CFG_TUD_NET_ENDPOINT_SIZE == 0 && len < sizeof(transmitted))
      transmitted[len++] = 0;
  }

  tx_offset = 0;
  tx_total = len;
  do_in_xfer();
}

#endif
